package cn.campus.auction;

import org.springframework.jdbc.core.JdbcTemplate;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;

@Component
public class AuctionExpiryWorker {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final long paymentWindowMinutes;
    private final TradeService trades;
    private final AuctionService auctions;
    private final MeterRegistry metrics;
    private final boolean cacheEnabled;

    public AuctionExpiryWorker(JdbcTemplate jdbc, TransactionTemplate transactions,
                               @Value("${auction.trade.payment-window-minutes:15}") long paymentWindowMinutes,
                               TradeService trades, AuctionService auctions, MeterRegistry metrics,
                               @Value("${auction.cache.enabled:true}") boolean cacheEnabled) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.paymentWindowMinutes = paymentWindowMinutes;
        this.trades = trades;
        this.auctions = auctions;
        this.metrics = metrics;
        this.cacheEnabled = cacheEnabled;
    }

    @Scheduled(fixedDelayString = "${auction.worker.expiry-scan-interval-ms}")
    public void scanExpiredAuctions() {
        List<Long> ids = jdbc.query("SELECT auction_id FROM auction WHERE status IN ('SCHEDULED','LIVE') AND end_at<=CURRENT_TIMESTAMP(3) ORDER BY end_at LIMIT 100",
                (rs, row) -> rs.getLong(1));
        ids.forEach(this::expireAuction);
    }

    @Scheduled(fixedDelayString = "${auction.worker.scan-interval-ms:1000}")
    public void scanExpiredPayments() {
        List<Long> ids = jdbc.query("SELECT trade_id FROM trade_order WHERE status='AWAITING_PAYMENT' AND payment_deadline<=CURRENT_TIMESTAMP(3) ORDER BY payment_deadline LIMIT 100",
                (rs, row) -> rs.getLong(1));
        ids.forEach(trades::expirePayment);
    }

    @Scheduled(fixedDelayString = "${auction.cache.verify-interval-ms:30000}")
    public void repairCacheSample() {
        if (!cacheEnabled) return;
        List<Long> ids = jdbc.query("SELECT auction_id FROM auction WHERE MOD(auction_id,97)=0 ORDER BY auction_id DESC LIMIT 100",
                (rs, row) -> rs.getLong(1));
        ids.stream().filter(auctions::reconcileCache).forEach(ignored -> metrics.counter("auction.cache.repaired").increment());
    }

    enum ExpiryResult { EXPIRED, ALREADY_HANDLED, NOT_DUE }

    ExpiryResult expireAuction(long auctionId) {
        ExpiryResult result = transactions.execute(status -> {
            var row = jdbc.query("""
                    SELECT status,leader_user_id,version,end_at<=CURRENT_TIMESTAMP(3) AS due
                    FROM auction WHERE auction_id=? FOR UPDATE
                    """, rs -> rs.next() ? new Row(rs.getString("status"), (Long) rs.getObject("leader_user_id"),
                    rs.getLong("version"), rs.getBoolean("due")) : null, auctionId);
            if (row == null || !(row.status.equals("SCHEDULED") || row.status.equals("LIVE"))) {
                return ExpiryResult.ALREADY_HANDLED;
            }
            if (!row.due) return ExpiryResult.NOT_DUE;
            String target = row.leaderUserId == null ? "ENDED_UNSOLD" : "ENDED_AWAITING_PAYMENT";
            int changed = jdbc.update("UPDATE auction SET status=?,version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE auction_id=? AND status=? AND version=? AND end_at<=CURRENT_TIMESTAMP(3)",
                    target, auctionId, row.status, row.version);
            if (changed == 1) {
                metrics.counter("auction.expiry.completed", "result", target).increment();
                jdbc.update("INSERT INTO auction_status_log(auction_id,from_status,to_status,reason) VALUES(?,?,?,'EXPIRY_WORKER')", auctionId, row.status, target);
                if (row.leaderUserId != null) {
                    jdbc.update("INSERT INTO trade_order(auction_id,campus_id,buyer_id,seller_id,amount_cents,status,payment_deadline) SELECT auction_id,campus_id,leader_user_id,seller_id,current_price_cents,'AWAITING_PAYMENT',? FROM auction WHERE auction_id=?",
                            Timestamp.from(Instant.now().plusSeconds(paymentWindowMinutes * 60)), auctionId);
                }
                jdbc.update("INSERT INTO outbox_event(aggregate_id,event_type,payload,available_at,status) VALUES(?,'AUCTION_ENDED',?,CURRENT_TIMESTAMP(3),'PENDING')",
                        auctionId, "{\"auctionId\":" + auctionId + ",\"status\":\"" + target + "\"}");
            }
            return changed == 1 ? ExpiryResult.EXPIRED : ExpiryResult.NOT_DUE;
        });
        if (result == ExpiryResult.EXPIRED) auctions.refreshCache(auctionId);
        return result;
    }

    private record Row(String status, Long leaderUserId, long version, boolean due) {}
}
