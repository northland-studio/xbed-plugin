package cn.xuanjian.xbedsync.report;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 生命周期事件本地队列。
 *
 * <p>目录结构：</p>
 * <pre>
 * plugins/XBedSync/queue/events/           每个待发送事件一个文件，文件名即 eventId
 * plugins/XBedSync/queue/events/&lt;eventId&gt;.json     待发送 / 退避重试中
 * plugins/XBedSync/queue/events/failed/&lt;eventId&gt;.json  永久失败（4xx），仅供排查
 * </pre>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li><b>先落盘再入队</b>：{@link #enqueue} 同步写盘成功后才进内存队列，
 *       主线程只做这一次小文件写入（单条事件约数百字节），不做任何网络 IO。</li>
 *   <li><b>重启恢复</b>：{@link #recover} 扫描目录，凡是存在的文件都视为待发送，
 *       eventId 来自文件名，因此进程崩溃后不会重新生成新 eventId。</li>
 *   <li><b>指数退避</b>：5s → 10s → 30s → 2min → 5min（上限 5min），按事件独立计时。</li>
 * </ul>
 */
public final class LifecycleQueue {

    /** 事件目录（相对 {@code plugins/XBedSync/queue}）。 */
    public static final String EVENTS_DIR_NAME = "events";
    /** 永久失败目录。 */
    public static final String FAILED_DIR_NAME = "failed";

    private static final String SUFFIX = ".json";
    private static final String TMP_SUFFIX = ".tmp";

    /** 退避阶梯（秒）；超过阶梯长度后固定使用最后一档。 */
    private static final long[] BACKOFF_SECONDS = {5L, 10L, 30L, 120L, 300L};

    private final File eventsDir;
    private final File failedDir;

    /** 待发送事件 id，按写入顺序排列（= 事件发生顺序）。 */
    private final LinkedHashSet<String> pending = new LinkedHashSet<String>();
    /** eventId → 重试状态。 */
    private final Map<String, RetryState> retryStates = new ConcurrentHashMap<String, RetryState>();

    private volatile long lastSuccessAt;
    private volatile long lastFailureAt;
    private volatile String lastFailureReason = "";
    private volatile String lastFailureEventId = "";
    private volatile String lastSuccessEventId = "";

    public LifecycleQueue(File queueDir) {
        this.eventsDir = new File(queueDir, EVENTS_DIR_NAME);
        this.failedDir = new File(eventsDir, FAILED_DIR_NAME);
        if (!eventsDir.exists() && !eventsDir.mkdirs()) {
            throw new IllegalStateException("无法创建事件队列目录: " + eventsDir.getAbsolutePath());
        }
        if (!failedDir.exists() && !failedDir.mkdirs()) {
            throw new IllegalStateException("无法创建事件失败目录: " + failedDir.getAbsolutePath());
        }
    }

    /**
     * 插件启动时调用：把磁盘上所有遗留事件按写入时间顺序恢复进内存队列。
     *
     * @return 恢复的事件条数
     */
    public int recover() {
        List<String> ids = listEventIds();
        int recovered = 0;
        synchronized (this) {
            for (String id : ids) {
                if (pending.add(id)) {
                    recovered++;
                }
            }
        }
        return recovered;
    }

    /**
     * 事件入队：先原子落盘，再进内存队列。落盘失败直接抛出，调用方负责记日志（宁可丢这条，不能重复发）。
     *
     * @param eventId 事件幂等键，同时作为文件名
     * @param json    事件对象 JSON 原文
     */
    public void enqueue(String eventId, String json) throws IOException {
        atomicWrite(new File(eventsDir, eventId + SUFFIX), json);
        synchronized (this) {
            pending.add(eventId);
        }
        retryStates.remove(eventId);
    }

    /** 该 eventId 是否已存在本地文件（用于 match.started 的「文件存在性双重判断」）。 */
    public boolean hasEvent(String eventId) {
        return new File(eventsDir, eventId + SUFFIX).isFile();
    }

    /**
     * 取一批已到重试时间的事件 id。
     *
     * @param limit 单批上限（服务端限制 20）
     */
    public List<String> readyIds(int limit) {
        if (limit <= 0) {
            return Collections.emptyList();
        }
        long now = System.currentTimeMillis();
        List<String> order;
        synchronized (this) {
            order = new ArrayList<String>(pending);
        }
        List<String> ready = new ArrayList<String>(limit);
        List<String> missing = new ArrayList<String>();
        for (String id : order) {
            RetryState state = retryStates.get(id);
            if (state != null && state.nextAttemptAt > now) {
                continue;
            }
            if (!new File(eventsDir, id + SUFFIX).isFile()) {
                // 文件已被外部删除，丢弃内存记录，避免它永久占住队列头部。
                missing.add(id);
                continue;
            }
            ready.add(id);
            if (ready.size() >= limit) {
                break;
            }
        }
        if (!missing.isEmpty()) {
            synchronized (this) {
                pending.removeAll(missing);
            }
        }
        return ready;
    }

    /** 读取事件原文；文件丢失返回 null。 */
    public String readEvent(String eventId) {
        File file = new File(eventsDir, eventId + SUFFIX);
        try {
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** 服务端已确认送达：删除本地文件并清空重试状态。 */
    public void markDelivered(String eventId) {
        File file = new File(eventsDir, eventId + SUFFIX);
        if (file.isFile() && !file.delete()) {
            file.deleteOnExit();
        }
        synchronized (this) {
            pending.remove(eventId);
        }
        retryStates.remove(eventId);
        lastSuccessAt = System.currentTimeMillis();
        lastSuccessEventId = eventId;
    }

    /**
     * 永久失败（服务端 4xx 语义错误）：移到 failed/ 归档，不再重试，避免无限打服务端。
     */
    public void markPermanentFailure(String eventId, String reason) {
        File source = new File(eventsDir, eventId + SUFFIX);
        if (source.isFile()) {
            try {
                move(source.toPath(), new File(failedDir, eventId + SUFFIX).toPath());
            } catch (IOException e) {
                source.deleteOnExit();
            }
        }
        synchronized (this) {
            pending.remove(eventId);
        }
        retryStates.remove(eventId);
        lastFailureAt = System.currentTimeMillis();
        lastFailureReason = reason;
        lastFailureEventId = eventId;
    }

    /** 可重试失败：累加次数并按阶梯延后下次尝试时间，文件保留在 events/。 */
    public void markRetry(String eventId, String reason) {
        RetryState state = retryStates.get(eventId);
        if (state == null) {
            state = new RetryState();
            retryStates.put(eventId, state);
        }
        state.attempts++;
        long delaySeconds = computeBackoffSeconds(state.attempts);
        state.nextAttemptAt = System.currentTimeMillis() + delaySeconds * 1000L;
        lastFailureAt = System.currentTimeMillis();
        lastFailureReason = reason;
        lastFailureEventId = eventId;
    }

    /** 退避阶梯：第 1 次失败等 5s，第 2 次 10s，第 3 次 30s，第 4 次 2min，第 5 次及以后 5min。 */
    public static long computeBackoffSeconds(int attempts) {
        if (attempts <= 0) {
            return BACKOFF_SECONDS[0];
        }
        int index = Math.min(attempts - 1, BACKOFF_SECONDS.length - 1);
        return BACKOFF_SECONDS[index];
    }

    /** 手动重试：清空所有退避计时（/xbedsync retry）。 */
    public void retryNow() {
        for (RetryState state : retryStates.values()) {
            state.nextAttemptAt = 0L;
        }
    }

    public int pendingCount() {
        synchronized (this) {
            return pending.size();
        }
    }

    /** 永久失败条数（扫描 failed/ 目录，条目数很少，开销可忽略）。 */
    public int failedCount() {
        String[] names = failedDir.list();
        return names == null ? 0 : names.length;
    }

    /** 正处于退避等待的事件条数。 */
    public int backoffCount() {
        long now = System.currentTimeMillis();
        int count = 0;
        for (RetryState state : retryStates.values()) {
            if (state.nextAttemptAt > now) {
                count++;
            }
        }
        return count;
    }

    /** 距离下一次可发送还有多少秒；无退避中的事件返回 0。 */
    public long getNextRetryInSeconds() {
        long now = System.currentTimeMillis();
        long earliest = Long.MAX_VALUE;
        for (RetryState state : retryStates.values()) {
            if (state.nextAttemptAt > now && state.nextAttemptAt < earliest) {
                earliest = state.nextAttemptAt;
            }
        }
        if (earliest == Long.MAX_VALUE) {
            return 0L;
        }
        return Math.max(0L, (earliest - now) / 1000L);
    }

    public long getLastSuccessAt() {
        return lastSuccessAt;
    }

    public long getLastFailureAt() {
        return lastFailureAt;
    }

    public String getLastFailureReason() {
        return lastFailureReason;
    }

    public String getLastFailureEventId() {
        return lastFailureEventId;
    }

    public String getLastSuccessEventId() {
        return lastSuccessEventId;
    }

    public File getEventsDir() {
        return eventsDir;
    }

    public File getFailedDir() {
        return failedDir;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /** 按写入时间升序列出待发送事件 id（不含 .tmp 与 failed/ 子目录内容）。 */
    private List<String> listEventIds() {
        File[] files = eventsDir.listFiles();
        if (files == null || files.length == 0) {
            return Collections.emptyList();
        }
        List<File> candidates = new ArrayList<File>();
        for (File file : files) {
            String name = file.getName();
            if (!file.isFile() || !name.endsWith(SUFFIX) || name.endsWith(TMP_SUFFIX)) {
                continue;
            }
            candidates.add(file);
        }
        Collections.sort(candidates, new Comparator<File>() {
            @Override
            public int compare(File left, File right) {
                int byTime = Long.valueOf(left.lastModified()).compareTo(Long.valueOf(right.lastModified()));
                return byTime != 0 ? byTime : left.getName().compareTo(right.getName());
            }
        });
        List<String> ids = new ArrayList<String>(candidates.size());
        for (File file : candidates) {
            ids.add(file.getName().substring(0, file.getName().length() - SUFFIX.length()));
        }
        return ids;
    }

    /**
     * 先写 .tmp 再原子改名，避免断电/关服时留下半截 JSON 被当成合法事件重发。
     */
    private static void atomicWrite(File target, String content) throws IOException {
        if (target.getParentFile() != null && !target.getParentFile().exists() && !target.getParentFile().mkdirs()) {
            throw new IOException("无法创建目录: " + target.getParentFile().getAbsolutePath());
        }
        File tmp = new File(target.getParentFile(), target.getName() + TMP_SUFFIX);
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        move(tmp.toPath(), target.toPath());
    }

    private static void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 单事件重试状态。 */
    private static final class RetryState {
        private int attempts;
        private volatile long nextAttemptAt;

        @Override
        public String toString() {
            return "RetryState{attempts=" + attempts + ", nextAttemptAt=" + nextAttemptAt + '}';
        }
    }

    /** 调试用：当前内存中的事件 id 快照。 */
    public List<String> snapshotIds() {
        synchronized (this) {
            return new ArrayList<String>(pending);
        }
    }

    @Override
    public String toString() {
        return "LifecycleQueue{pending=" + pendingCount()
                + ", failed=" + failedCount()
                + ", dir=" + eventsDir.getAbsolutePath() + '}';
    }

    /** 便于诊断：返回退避阶梯的可读描述。 */
    public static String describeBackoff() {
        return Arrays.toString(BACKOFF_SECONDS) + " 秒（上限 " + BACKOFF_SECONDS[BACKOFF_SECONDS.length - 1] + "s）";
    }
}
