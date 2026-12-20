package cn.campus.auction;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class ReconciliationWorker {
    private static final Logger log = LoggerFactory.getLogger(ReconciliationWorker.class);
    private final JdbcTemplate jdbc;
    private final MeterRegistry metrics;
    private final AtomicLong lastIssueCount = new AtomicLong();

    public ReconciliationWorker(JdbcTemplate jdbc, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
        metrics.gauge("auction.reconcile.last_issue_count", lastIssueCount);
    }

    @Scheduled(fixedDelayString = "${auction.reconcile.interval-ms:60000}")
    public void runReadOnlyChecks() {
        Map<String, Long> issues = new LinkedHashMap<>();
        issues.put("wallet_snapshot", count("""
                SELECT COUNT(*) FROM wallet_account w
                LEFT JOIN (SELECT user_id,SUM(available_delta_cents) available_total,
                                  SUM(frozen_delta_cents) frozen_total
                           FROM wallet_ledger GROUP BY user_id) l ON l.user_id=w.user_id
                WHERE w.available_cents<>COALESCE(l.available_total,0)
                   OR w.frozen_cents<>COALESCE(l.frozen_total,0)
                """));
        issues.put("ledger_balance", count("""
                SELECT COUNT(*) FROM (
                  SELECT biz_no FROM wallet_ledger WHERE entry_type<>'OPENING_BALANCE'
                  GROUP BY biz_no HAVING SUM(available_delta_cents+frozen_delta_cents)<>0
                ) unbalanced
                """));
        issues.put("ended_without_trade", count("""
                SELECT COUNT(*) FROM auction a LEFT JOIN trade_order t ON t.auction_id=a.auction_id
                WHERE a.status='ENDED_AWAITING_PAYMENT' AND t.trade_id IS NULL
                """));
        issues.put("completed_trade_mismatch", count("""
                SELECT COUNT(*) FROM trade_order t JOIN auction a ON a.auction_id=t.auction_id
                WHERE (t.status='COMPLETED' AND a.status<>'COMPLETED')
                   OR (a.status='COMPLETED' AND t.status<>'COMPLETED')
                """));
        issues.forEach((check, count) -> {
            if (count > 0) {
                metrics.counter("auction.reconcile.issue", "check", check).increment(count);
                log.error("auction reconciliation found inconsistencies check={} count={}", check, count);
            }
        });
        lastIssueCount.set(issues.values().stream().mapToLong(Long::longValue).sum());
    }

    private long count(String sql) {
        Long result = jdbc.queryForObject(sql, Long.class);
        return result == null ? 0 : result;
    }
}
