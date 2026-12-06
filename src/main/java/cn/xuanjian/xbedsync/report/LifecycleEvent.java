package cn.xuanjian.xbedsync.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import cn.xuanjian.xbedsync.util.TimeUtil;

/**
 * 比赛生命周期事件（上报契约 schemaVersion=1，端点 POST /api/ingest/events）。
 *
 * <p>与「最终比赛结果」上报（{@link PayloadBuilder}）的区别：本类是过程事件，
 * 一场比赛会产生多条，每条都带自己的 {@code eventId} 作为幂等键。
 * 服务端按 eventId 去重，因此**同一个事件重发必须复用同一个 eventId**，
 * 重试由 {@link LifecycleQueue} 直接重发磁盘上的原始 JSON 完成。</p>
 *
 * <p>字段约定（与服务端已实现的口径一致）：
 * <ul>
 *   <li>{@code participants} 仅 {@code match.started} 输出（开赛瞬间的参赛者快照）；</li>
 *   <li>{@code participant} 仅 {@code participant.joined} / {@code participant.left} 输出；</li>
 *   <li>{@code abnormal} / {@code abnormalReason} / {@code data} 恒输出，便于服务端统一解析。</li>
 * </ul>
 * </p>
 */
public final class LifecycleEvent {

    /** 开赛事件。 */
    public static final String TYPE_MATCH_STARTED = "match.started";
    /** 开赛后加入（含重连）。 */
    public static final String TYPE_PARTICIPANT_JOINED = "participant.joined";
    /** 开赛后离开（主动退出，不含观战）。 */
    public static final String TYPE_PARTICIPANT_LEFT = "participant.left";
    /** 比赛结束（复用最终结果上报的 endReason / winnerTeam / endedAt）。 */
    public static final String TYPE_MATCH_FINISHED = "match.finished";
    /** 比赛异常结束标记。 */
    public static final String TYPE_MATCH_ABNORMAL = "match.abnormal";

    /** participant.left 的离开原因：主动退出。 */
    public static final String REASON_QUIT = "quit";

    private final String eventId;
    private final String type;
    private final String matchId;
    private final Instant occurredAt;
    private final String arena;
    private final String arenaDisplay;
    private final String mode;

    /** 仅 match.started 使用。 */
    private final List<Participant> participants;

    /** 仅 participant.joined / participant.left 使用。 */
    private final String participantGameId;
    private final String participantTeam;

    private final boolean abnormal;
    private final String abnormalReason;
    private final String dataJson;

    private LifecycleEvent(String eventId, String type, String matchId, Instant occurredAt,
                           String arena, String arenaDisplay, String mode,
                           List<Participant> participants,
                           String participantGameId, String participantTeam,
                           boolean abnormal, String abnormalReason, String dataJson) {
        this.eventId = eventId;
        this.type = type;
        this.matchId = matchId;
        this.occurredAt = occurredAt;
        this.arena = arena;
        this.arenaDisplay = arenaDisplay;
        this.mode = mode;
        this.participants = participants;
        this.participantGameId = participantGameId;
        this.participantTeam = participantTeam;
        this.abnormal = abnormal;
        this.abnormalReason = abnormalReason;
        this.dataJson = dataJson;
    }

    /**
     * 构造 match.started 事件。
     *
     * @param participants 开赛瞬间的参赛者快照，顺序即队伍编号顺序
     */
    public static LifecycleEvent matchStarted(String eventId, String matchId, Instant occurredAt,
                                              String arena, String arenaDisplay, String mode,
                                              List<Participant> participants) {
        List<Participant> snapshot = participants == null
                ? new ArrayList<Participant>() : new ArrayList<Participant>(participants);
        return new LifecycleEvent(eventId, TYPE_MATCH_STARTED, matchId, occurredAt,
                arena, arenaDisplay, mode, snapshot, null, null, false, null, "{}");
    }

    /**
     * 构造 participant.joined / participant.left 事件。
     *
     * @param reason 仅 participant.left 使用，joined 传 null
     */
    public static LifecycleEvent participantEvent(String type, String eventId, String matchId, Instant occurredAt,
                                                  String arena, String arenaDisplay, String mode,
                                                  String gameId, String team, String reason) {
        String data = reason == null ? "{}" : Json.object().put("reason", reason).end();
        return new LifecycleEvent(eventId, type, matchId, occurredAt,
                arena, arenaDisplay, mode, null, gameId, team, false, null, data);
    }

    /**
     * 构造 match.finished 事件。
     *
     * <p>endReason / winnerTeam / endedAt 与最终比赛结果上报完全同源（{@link cn.xuanjian.xbedsync.match.Match}），
     * 保证两条通道的比赛口径不会分叉。</p>
     */
    public static LifecycleEvent matchFinished(String eventId, String matchId, Instant occurredAt,
                                               String arena, String arenaDisplay, String mode,
                                               String endReason, String winnerTeam, Instant endedAt,
                                               boolean draw, boolean abnormal, String abnormalReason) {
        Json.Obj data = Json.object();
        data.put("endReason", endReason);
        data.put("winnerTeam", winnerTeam);
        data.put("endedAt", endedAt == null ? null : TimeUtil.iso(endedAt));
        data.put("isDraw", draw);
        return new LifecycleEvent(eventId, TYPE_MATCH_FINISHED, matchId, occurredAt,
                arena, arenaDisplay, mode, null, null, null, abnormal, abnormalReason, data.end());
    }

    /**
     * 构造 match.abnormal 事件（异常结束标记，紧跟 match.finished 之后上报）。
     */
    public static LifecycleEvent matchAbnormal(String eventId, String matchId, Instant occurredAt,
                                               String arena, String arenaDisplay, String mode,
                                               String endReason, String abnormalReason) {
        Json.Obj data = Json.object();
        data.put("endReason", endReason);
        return new LifecycleEvent(eventId, TYPE_MATCH_ABNORMAL, matchId, occurredAt,
                arena, arenaDisplay, mode, null, null, null, true, abnormalReason, data.end());
    }

    /** 幂等键：写入磁盘后永久复用，重试不得更换。 */
    public String getEventId() {
        return eventId;
    }

    public String getType() {
        return type;
    }

    /**
     * 序列化为事件对象 JSON（不含外层 {"schemaVersion":1,"events":[...]} 包装）。
     * 抽成纯文本是为了让队列可以直接把它原样写盘、原样重发。
     */
    public String toJson() {
        Json.Obj root = Json.object();
        root.put("eventId", eventId);
        root.put("type", type);
        root.put("matchId", matchId);
        root.put("occurredAt", TimeUtil.iso(occurredAt));
        root.put("arena", arena);
        root.put("arenaDisplay", arenaDisplay);
        root.put("mode", mode);
        if (participants != null) {
            Json.Arr array = Json.array();
            for (Participant participant : participants) {
                Json.Obj item = Json.object();
                item.put("gameId", participant.getGameId());
                item.put("team", participant.getTeam());
                item.put("uuid", participant.getUuid());
                array.addRaw(item.end());
            }
            root.putRaw("participants", array.end());
        }
        if (participantGameId != null) {
            Json.Obj participant = Json.object();
            participant.put("gameId", participantGameId);
            participant.put("team", participantTeam);
            root.putRaw("participant", participant.end());
        }
        root.put("abnormal", abnormal);
        root.put("abnormalReason", abnormalReason);
        root.putRaw("data", dataJson);
        return root.end();
    }

    /** 参赛者快照项（match.started 的 participants[] 元素）。 */
    public static final class Participant {

        private final String uuid;
        private final String gameId;
        private final String team;

        public Participant(String uuid, String gameId, String team) {
            this.uuid = uuid;
            this.gameId = gameId;
            this.team = team;
        }

        public String getUuid() {
            return uuid;
        }

        public String getGameId() {
            return gameId;
        }

        public String getTeam() {
            return team;
        }
    }
}
