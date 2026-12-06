package cn.xuanjian.xbedsync.match;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import cn.xuanjian.xbedsync.report.LifecycleEvent;

/**
 * 单场比赛的生命周期事件会话状态。
 *
 * <p>只被主线程访问（开赛/进人/掉人/结束都发生在服务端主线程），因此不加锁。</p>
 *
 * <p>核心职责是<b>幂等</b>：</p>
 * <ul>
 *   <li>三个「一次性事件」（started / finished / abnormal）的 eventId 在会话创建时就生成，
 *       之后无论重试多少次都复用同一个 eventId，服务端按 eventId 去重；</li>
 *   <li>每类事件是否已上报用布尔标记记录，配合本地队列的文件存在性判断，
 *       避免 startMatch 被重复调用时把 match.started 发两遍；</li>
 *   <li>joined/left 用「gameId + type + 秒级时间」做短窗口去重，
 *       挡住 BedWars1058 在某些路径上对同一玩家连续触发两次 join/rejoin 的抖动。</li>
 * </ul>
 */
public final class MatchSession {

    private final UUID matchId;
    private final String arenaName;
    private final String arenaDisplay;
    private final String mode;

    /** 开赛瞬间的参赛者快照（后续 join/leave 不改动它，保证 match.started 可重发一致）。 */
    private final List<LifecycleEvent.Participant> participants;

    private final String startedEventId;
    private final String finishedEventId;
    private final String abnormalEventId;

    private boolean startedSent;
    private boolean finishedSent;
    private boolean abnormalSent;

    /** 去重窗口：key = gameId|type，value = 秒级时间戳。 */
    private final Map<String, Long> recentEmits = new HashMap<String, Long>();

    public MatchSession(UUID matchId, String arenaName, String arenaDisplay, String mode,
                        List<LifecycleEvent.Participant> participants) {
        this.matchId = matchId;
        this.arenaName = arenaName;
        this.arenaDisplay = arenaDisplay;
        this.mode = mode;
        this.participants = participants == null
                ? Collections.<LifecycleEvent.Participant>emptyList()
                : Collections.unmodifiableList(new ArrayList<LifecycleEvent.Participant>(participants));
        this.startedEventId = UUID.randomUUID().toString();
        this.finishedEventId = UUID.randomUUID().toString();
        this.abnormalEventId = UUID.randomUUID().toString();
    }

    /**
     * 短窗口去重：同一玩家同一类事件在同一秒内只放行一次。
     *
     * @param key    去重键（gameId + "|" + type）
     * @param second 当前秒级时间戳
     * @return true 表示本次可以上报
     */
    public boolean allowEmit(String key, long second) {
        Long last = recentEmits.get(key);
        if (last != null && last.longValue() == second) {
            return false;
        }
        recentEmits.put(key, Long.valueOf(second));
        return true;
    }

    public UUID getMatchId() {
        return matchId;
    }

    public String getMatchIdString() {
        return matchId.toString();
    }

    public String getArenaName() {
        return arenaName;
    }

    public String getArenaDisplay() {
        return arenaDisplay;
    }

    public String getMode() {
        return mode;
    }

    public List<LifecycleEvent.Participant> getParticipants() {
        return participants;
    }

    public String getStartedEventId() {
        return startedEventId;
    }

    public String getFinishedEventId() {
        return finishedEventId;
    }

    public String getAbnormalEventId() {
        return abnormalEventId;
    }

    public boolean isStartedSent() {
        return startedSent;
    }

    public void setStartedSent(boolean startedSent) {
        this.startedSent = startedSent;
    }

    public boolean isFinishedSent() {
        return finishedSent;
    }

    public void setFinishedSent(boolean finishedSent) {
        this.finishedSent = finishedSent;
    }

    public boolean isAbnormalSent() {
        return abnormalSent;
    }

    public void setAbnormalSent(boolean abnormalSent) {
        this.abnormalSent = abnormalSent;
    }

    @Override
    public String toString() {
        return "MatchSession{matchId=" + matchId
                + ", arena=" + arenaName
                + ", participants=" + participants.size()
                + ", startedSent=" + startedSent
                + ", finishedSent=" + finishedSent + '}';
    }
}
