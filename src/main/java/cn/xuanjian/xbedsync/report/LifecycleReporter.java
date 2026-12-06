package cn.xuanjian.xbedsync.report;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.scheduler.BukkitTask;

import cn.xuanjian.xbedsync.XBedSync;
import cn.xuanjian.xbedsync.config.PluginConfig;

/**
 * 生命周期事件上报器：批量组包 → HMAC 签名 → POST {apiBaseUrl}/ingest/events。
 *
 * <p>与最终结果上报（{@link ReportSender}）共用同一套签名与成功判定标准：
 * <b>HTTP 2xx + Content-Type 含 json + body 匹配 {@code "ok"\s*:\s*true}</b>。
 * 三个条件缺一不可，目的是防止 nginx 的 SPA 回退把事件吞进一个 200 的 HTML 页面。</p>
 *
 * <p>线程模型：入队发生在主线程（只写一个小文件），发送全部异步；
 * 同一时刻最多只有一个 flush 在跑（{@link AtomicBoolean} 互斥）。</p>
 */
public final class LifecycleReporter {

    /** 新端点（apiBaseUrl 已含 /api，最终形如 https://xbed.xuanjian.top/api/ingest/events）。 */
    public static final String ENDPOINT = "/ingest/events";

    /** 服务端明确「负载本身有问题」的状态码：重试无意义，直接归档到 failed/。 */
    private static final int[] PERMANENT_FAILURE_CODES = {400, 404, 409, 413, 415, 422};

    private final XBedSync plugin;
    private final PluginConfig config;
    private final LifecycleQueue queue;
    private final ReportSender sender;

    private final AtomicBoolean flushing = new AtomicBoolean(false);
    private volatile BukkitTask flushTask;
    private volatile boolean running;

    private volatile long lastFlushAt;
    private volatile int lastBatchSize;

    public LifecycleReporter(XBedSync plugin, PluginConfig config, LifecycleQueue queue, ReportSender sender) {
        this.plugin = plugin;
        this.config = config;
        this.queue = queue;
        this.sender = sender;
    }

    /**
     * 启动定时 flush，并立即补发一次（重启后恢复的事件不必等满一个周期）。
     */
    public void start() {
        if (!config.isLifecycleEnabled()) {
            info("生命周期事件上报已关闭（lifecycle.enabled=false）");
            return;
        }
        running = true;
        long period = Math.max(1, config.getLifecycleFlushIntervalSeconds()) * 20L;
        this.flushTask = plugin.getServer().getScheduler().runTaskTimerAsynchronously(plugin, new Runnable() {
            @Override
            public void run() {
                flushOnce();
            }
        }, period, period);
        info("生命周期事件上报已启动：每 " + Math.max(1, config.getLifecycleFlushIntervalSeconds())
                + " 秒 flush 一次，单批上限 " + config.getLifecycleBatchSize()
                + " 条，待发送 " + queue.pendingCount() + " 条" + backoffHint());
        flushAsync();
    }

    public void stop() {
        running = false;
        BukkitTask task = flushTask;
        if (task != null) {
            task.cancel();
            flushTask = null;
        }
    }

    /**
     * 事件入队（主线程调用）：先落盘再入内存队列，然后异步触发一次 flush，绝不阻塞游戏线程。
     *
     * @return 是否成功入队
     */
    public boolean enqueue(LifecycleEvent event) {
        if (!config.isLifecycleEnabled() || event == null) {
            return false;
        }
        try {
            queue.enqueue(event.getEventId(), event.toJson());
        } catch (Exception e) {
            plugin.getLogger().warning("[XBedSync] 生命周期事件落盘失败，已丢弃 type=" + event.getType()
                    + " eventId=" + event.getEventId() + " 原因: " + e.getMessage());
            return false;
        }
        debug("事件入队 type=" + event.getType() + " eventId=" + event.getEventId());
        flushAsync();
        return true;
    }

    /** 该事件是否已经在队列/失败归档里（用于重启后避免重复上报）。 */
    public boolean hasEvent(String eventId) {
        if (!config.isLifecycleEnabled() || eventId == null) {
            return false;
        }
        return queue.hasEvent(eventId);
    }

    /** 触发一次异步 flush；已有 flush 在跑时直接返回（不排队、不堆积任务）。 */
    public void flushAsync() {
        if (!config.isLifecycleEnabled()) {
            return;
        }
        if (!running && queue.pendingCount() == 0) {
            return;
        }
        if (!flushing.compareAndSet(false, true)) {
            return;
        }
        try {
            plugin.getServer().getScheduler().runTaskAsynchronously(plugin, new Runnable() {
                @Override
                public void run() {
                    try {
                        flushOnce();
                    } finally {
                        flushing.set(false);
                    }
                }
            });
        } catch (RuntimeException e) {
            // 调度器已关闭（关服流程中），释放标记，交由 flushBlocking 处理。
            flushing.set(false);
        }
    }

    /**
     * 同步发送一批事件（关服前由 onDisable 直接调用）。
     *
     * <p>只发一批（≤ batchSize 条），未发完的事件留在磁盘上，下次启动由
     * {@link LifecycleQueue#recover()} 恢复，避免关服卡在网络超时上。</p>
     */
    public void flushBlocking() {
        if (!config.isLifecycleEnabled()) {
            return;
        }
        if (queue.pendingCount() == 0) {
            return;
        }
        if (!flushing.compareAndSet(false, true)) {
            return;
        }
        try {
            flushOnce();
        } finally {
            flushing.set(false);
        }
    }

    /**
     * 发送一批事件：成功 → 删除本地文件；4xx 语义错误 → 归档 failed/；其余 → 指数退避重试。
     */
    private void flushOnce() {
        if (!config.isLifecycleEnabled()) {
            return;
        }
        try {
            List<String> batch = queue.readyIds(config.getLifecycleBatchSize());
            if (batch.isEmpty()) {
                return;
            }
            String payload = buildBody(batch);
            if (payload == null) {
                // 整批文件都已丢失，本次没有可发送内容。
                return;
            }
            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            ReportResult result = sender.send("POST", ENDPOINT, body);
            lastFlushAt = System.currentTimeMillis();
            lastBatchSize = batch.size();
            if (result.isSuccess()) {
                // 200 + ok:true 即整批已送达；服务端把已存在的 eventId 归到 duplicates 里，
                // 它们同样是「已送达」，所以这里统一删文件。
                for (String eventId : batch) {
                    queue.markDelivered(eventId);
                }
                info("生命周期事件已送达 " + batch.size() + " 条"
                        + (result.isDuplicate() ? "（服务端返回 duplicate 标记）" : "")
                        + "，剩余 " + queue.pendingCount() + " 条");
                return;
            }
            handleFailure(batch, result);
        } catch (Exception e) {
            plugin.getLogger().warning("[XBedSync] 生命周期事件 flush 异常: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        }
    }

    private void handleFailure(List<String> batch, ReportResult result) {
        int code = result.getHttpCode();
        String reason = result.describe();
        if (isPermanentFailure(code)) {
            for (String eventId : batch) {
                queue.markPermanentFailure(eventId, reason);
            }
            plugin.getLogger().severe("[XBedSync] 生命周期事件被服务端拒绝（HTTP " + code + "），"
                    + batch.size() + " 条已归档到 " + queue.getFailedDir().getAbsolutePath()
                    + "，不再重试。原因: " + reason);
            return;
        }
        for (String eventId : batch) {
            queue.markRetry(eventId, reason);
        }
        String hint = "";
        if (code == 401 || code == 403) {
            hint = "（检查 hmacSecret / serverKey 是否与服务端一致，以及本机时钟是否偏移）";
        } else if (code == 429) {
            hint = "（服务端限速，稍后自动重试）";
        } else if (code < 0) {
            hint = "（网络不可达，稍后自动重试）";
        }
        plugin.getLogger().warning("[XBedSync] 生命周期事件发送失败 HTTP " + code + "，"
                + batch.size() + " 条进入退避队列，下次重试约 "
                + queue.getNextRetryInSeconds() + "s 后" + hint + " 原因: " + reason);
    }

    /**
     * 组包：{"schemaVersion":1,"events":[<事件 JSON 原文>, ...]}。
     * 事件原文直接取磁盘文件，不复用内存对象，保证重发字节与首次发送完全一致。
     */
    private String buildBody(List<String> batch) {
        StringBuilder sb = new StringBuilder(256 + batch.size() * 384);
        sb.append("{\"schemaVersion\":").append(PayloadBuilder.SCHEMA_VERSION).append(",\"events\":[");
        boolean first = true;
        int appended = 0;
        for (String eventId : batch) {
            String raw = queue.readEvent(eventId);
            if (raw == null) {
                // 文件被删/损坏：这条已无法重发，从队列移除，避免永远堵在队头。
                queue.markDelivered(eventId);
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            appended++;
            sb.append(raw);
        }
        sb.append("]}");
        return appended == 0 ? null : sb.toString();
    }

    private static boolean isPermanentFailure(int code) {
        for (int permanent : PERMANENT_FAILURE_CODES) {
            if (code == permanent) {
                return true;
            }
        }
        return false;
    }

    private String backoffHint() {
        if (queue.backoffCount() == 0) {
            return "";
        }
        return "，其中 " + queue.backoffCount() + " 条退避中（约 " + queue.getNextRetryInSeconds() + "s 后重试）";
    }

    public int getPendingCount() {
        return queue.pendingCount();
    }

    public int getFailedCount() {
        return queue.failedCount();
    }

    public File getEventsDir() {
        return queue.getEventsDir();
    }

    public long getLastFlushAt() {
        return lastFlushAt;
    }

    public int getLastBatchSize() {
        return lastBatchSize;
    }

    public boolean isRunning() {
        return running;
    }

    private void info(String message) {
        plugin.getLogger().info("[XBedSync] " + message);
    }

    private void debug(String message) {
        if (config.isDebug()) {
            plugin.getLogger().info("[XBedSync][DEBUG] " + message);
        }
    }
}
