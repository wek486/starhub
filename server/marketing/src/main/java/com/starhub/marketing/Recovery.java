package com.starhub.marketing;

import java.time.Duration;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.*;

/**
 * Safe rebuild and resume of a campaign's Redis admission state (V0.8, replaces the V0.7 rebuild that
 * only looked at RabbitMQ's ready count).
 * <p>
 * Rebuild runs only when nothing can still change the ledger: admission paused, no PROCESSING or
 * RECONCILING claim, no PENDING compensation, RabbitMQ ready = 0, no unacknowledged message (from the
 * management API when configured, otherwise from the workers' BUSY markers), Stream pending = 0 and
 * no undelivered entry. When a number cannot be obtained the rebuild is refused. The checks run again
 * inside one database transaction that holds the campaign row lock (every stock decrement waits for
 * it), and the Redis-side conditions are re-checked atomically by rebuild.lua. A Redis lock prevents
 * two administrators from recovering the same campaign at once. The rebuild raises the recovery
 * epoch: an event that was still in a relay's memory and arrives later cannot issue a voucher.
 * The campaign stays paused; resume runs the reconciliation and refuses on any blocking problem.
 */
@Service
public class Recovery {
    private static final Logger log = LoggerFactory.getLogger(Recovery.class);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Campaigns campaigns;
    private final Reservations redis;
    private final StringRedisTemplate template;
    private final Reconciler reconciler;
    private final OpsLog ops;

    Recovery(JdbcTemplate db, PlatformTransactionManager manager, Campaigns campaigns, Reservations redis,
             StringRedisTemplate template, Reconciler reconciler, OpsLog ops) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.campaigns = campaigns;
        this.redis = redis;
        this.template = template;
        this.reconciler = reconciler;
        this.ops = ops;
    }

    public record Check(String name, boolean ok, String detail) {}

    public record Preflight(String operation, boolean allowed, List<Check> checks, List<Reconciler.Problem> problems) {}

    Preflight preflight(long id, String operation) {
        Campaigns.Campaign c = campaigns.find(id).orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "活动不存在"));
        return switch (operation) {
            case "rebuild" -> rebuildChecks(c);
            case "resume" -> resumeChecks(c);
            default -> throw new ResponseStatusException(BAD_REQUEST, "op 只能是 rebuild 或 resume");
        };
    }

    private Preflight rebuildChecks(Campaigns.Campaign c) {
        List<Check> checks = new ArrayList<>();
        long id = c.id();
        checks.add(new Check("WARMED", c.warmedAt() != null, c.warmedAt() != null ? "已预热" : "活动尚未预热"));
        String paused = safe(() -> redis.paused(id));
        boolean metaGone = !"hash".equals(safe(() -> redis.type(Reservations.key(id, "meta"))));
        boolean stopped = c.pausedReason() != null || metaGone || (paused != null && !"0".equals(paused));
        checks.add(new Check("ADMISSION_PAUSED", stopped, stopped ? "受理已暂停（" + Objects.requireNonNullElse(
                c.pausedReason(), Objects.requireNonNullElse(paused, "元数据缺失")) + "）" : "请先暂停受理"));
        var ledger = campaigns.ledger(id);
        checks.add(new Check("NO_OPEN_CLAIMS", ledger.reconciling() == 0,
                "处理中或待核对的领取 " + ledger.reconciling()));
        checks.add(new Check("NO_PENDING_COMPENSATION", ledger.compensationPending() == 0,
                "待执行补偿 " + ledger.compensationPending()));
        Reconciler.Pipeline p;
        try {
            p = reconciler.pipeline(id);
        } catch (RuntimeException unavailable) {
            checks.add(new Check("PIPELINE_READABLE", false, "无法读取 Stream / RabbitMQ / 消费者状态：" + unavailable.getMessage()));
            return new Preflight("rebuild", false, checks, List.of());
        }
        long ready = p.queue().ready();
        checks.add(new Check("QUEUE_READY_ZERO", ready == 0,
                ready < 0 ? "无法读取 RabbitMQ ready 数量，禁止重建" : "RabbitMQ ready " + ready + "（共享队列）"));
        if (p.queue().unacked() != null)
            checks.add(new Check("QUEUE_UNACKED_ZERO", p.queue().unacked() == 0,
                    "RabbitMQ unacked " + p.queue().unacked() + "（管理接口采样）"));
        else
            checks.add(new Check("QUEUE_UNACKED_ZERO", p.workersKnown() && p.busyWorkers() == 0, !p.workersKnown()
                    ? "未配置管理接口且无法读取消费者标记，unacked 未知，禁止重建"
                    : "未配置管理接口，按消费者标记推断：处理中的消费者 " + p.busyWorkers()));
        checks.add(new Check("WORKERS_IDLE", p.workersKnown() && p.busyWorkers() == 0,
                p.workersKnown() ? "正在消费（事务中）的实例 " + p.busyWorkers() : "无法读取消费者标记"));
        checks.add(new Check("STREAM_DRAINED", p.streamPending() == 0 && p.streamUndelivered() == 0,
                p.streamExists() ? "Stream pending " + p.streamPending() + "，未转发 " + p.streamUndelivered()
                        : "Stream 不存在（键已丢失），转发中的旧消息由恢复纪元隔离"));
        boolean allowed = checks.stream().allMatch(Check::ok);
        return new Preflight("rebuild", allowed, checks, List.of());
    }

    private Preflight resumeChecks(Campaigns.Campaign c) {
        List<Check> checks = new ArrayList<>();
        long id = c.id();
        checks.add(new Check("WARMED", c.warmedAt() != null, c.warmedAt() != null ? "已预热" : "活动尚未预热"));
        boolean meta = "hash".equals(safe(() -> redis.type(Reservations.key(id, "meta"))));
        Long stock = safe(() -> redis.stock(id));
        checks.add(new Check("KEYS_PRESENT", meta && stock != null, meta && stock != null ? "元数据与库存键完整"
                : "Redis 关键键缺失，请先执行安全恢复"));
        Integer epoch = safe(() -> redis.epoch(id));
        checks.add(new Check("EPOCH_MATCH", epoch != null && epoch == c.epoch(),
                "Redis 纪元 " + epoch + "，数据库纪元 " + c.epoch()));
        Reconciler.Report report;
        try {
            report = reconciler.reconcile(id);
        } catch (RuntimeException unavailable) {
            checks.add(new Check("RECONCILED", false, "对账失败：" + unavailable.getMessage()));
            return new Preflight("resume", false, checks, List.of());
        }
        List<Reconciler.Problem> blocking = report.problems().stream().filter(x -> "BLOCKING".equals(x.severity())).toList();
        checks.add(new Check("RECONCILED", blocking.isEmpty(), blocking.isEmpty() ? "对账无阻断问题"
                : "对账发现阻断问题：" + String.join("、", blocking.stream().map(Reconciler.Problem::code).toList())));
        return new Preflight("resume", checks.stream().allMatch(Check::ok), checks, report.problems());
    }

    private static <T> T safe(java.util.function.Supplier<T> read) {
        try {
            return read.get();
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0", Long.class);

    private <T> T exclusive(long id, java.util.function.Supplier<T> work) {
        String lock = Reservations.key(id, "recovery-lock");
        String token = UUID.randomUUID().toString();
        if (!Boolean.TRUE.equals(template.opsForValue().setIfAbsent(lock, token, Duration.ofSeconds(60))))
            throw new ResponseStatusException(CONFLICT, "另一位管理员正在恢复该活动，请稍后刷新");
        try {
            return work.get();
        } finally {
            try {
                template.execute(UNLOCK, List.of(lock), token);
            } catch (RuntimeException ignored) {
                // expires after 60 s
            }
        }
    }

    private static void require(Preflight preflight) {
        for (Check check : preflight.checks())
            if (!check.ok()) throw new ResponseStatusException(CONFLICT, "恢复前检查未通过：" + check.name() + "，" + check.detail());
    }

    Campaigns.Campaign rebuild(long operator, long id, String reason, String trace) {
        String why = OpsLog.reason(reason);
        return exclusive(id, () -> tx.execute(status -> {
            Campaigns.Campaign c = campaigns.lock(id);
            // Checked again under the row lock: no stock decrement can commit while we hold it.
            require(rebuildChecks(c));
            Map<Long, String> holders = new LinkedHashMap<>();
            Set<String> known = new HashSet<>();
            db.query("SELECT user_id,request_id FROM voucher WHERE campaign_id=? ORDER BY id",
                    rs -> { holders.put(rs.getLong(1), rs.getString(2)); }, id);
            db.query("SELECT request_id FROM claim_request WHERE campaign_id=?", rs -> { known.add(rs.getString(1)); }, id);
            List<String> lost = new ArrayList<>();
            redis.requests(id).forEach((request, pending) -> {
                if ("PROCESSING".equals(pending.state()) && !known.contains(request)) lost.add(request);
            });
            int epoch = c.epoch() + 1;
            db.update("""
                UPDATE campaign SET epoch=?,paused_reason='REBUILT',updated_at=UTC_TIMESTAMP(3) WHERE id=?
                """, epoch, id);
            String result = redis.rebuild(c, Campaigns.expireAt(c), c.remaining(), epoch, holders, lost);
            if (!"REBUILT".equals(result)) throw new ResponseStatusException(CONFLICT, "恢复被 Redis 拒绝：" + result);
            String detail = "stock=" + c.remaining() + " holders=" + holders.size() + " lost=" + lost.size() + " epoch=" + epoch;
            campaigns.event(id, "REBUILT", operator, detail, trace);
            ops.record(id, null, "REBUILD", operator, why, "epoch " + c.epoch(), "epoch " + epoch + " PAUSED", detail, trace);
            log.warn("Campaign {} rebuilt by {}: {}", id, operator, detail);
            return campaigns.find(id).orElseThrow();
        }));
    }

    Campaigns.Campaign resume(long operator, long id, String reason, String trace) {
        String why = OpsLog.reason(reason);
        return exclusive(id, () -> tx.execute(status -> {
            Campaigns.Campaign c = campaigns.lock(id);
            Preflight checks = resumeChecks(c);
            require(checks);
            redis.pause(id, "0");
            db.update("UPDATE campaign SET paused_reason=NULL,updated_at=UTC_TIMESTAMP(3) WHERE id=?", id);
            campaigns.event(id, "RESUMED", operator, "", trace);
            ops.record(id, null, "RESUME", operator, why, "PAUSED " + Objects.requireNonNullElse(c.pausedReason(), ""),
                    "LIVE", "checks passed", trace);
            return campaigns.find(id).orElseThrow();
        }));
    }
}
