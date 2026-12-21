package cn.campus.auction;

import org.springframework.dao.DuplicateKeyException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class AuctionService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AuctionDetailCache cache;
    private final MeterRegistry metrics;

    public AuctionService(JdbcTemplate jdbc, TransactionTemplate transactions, AuctionDetailCache cache, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.cache = cache;
        this.metrics = metrics;
    }

    public AuctionView publish(long sellerId, AuctionController.PublishRequest request) {
        if (!request.endAt().isAfter(request.startAt())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "endAt must be after startAt");
        }
        long id = transactions.execute(status -> {
            jdbc.update("INSERT INTO auction(campus_id,seller_id,title,description,starting_price_cents,current_price_cents,min_increment_cents,start_at,end_at,status,version) VALUES(?,?,?,?,?,?,?,?,?,?,0)",
                    request.campusId(), sellerId, request.title(), request.description(), request.startingPriceCents(), request.startingPriceCents(), request.minIncrementCents(), Timestamp.from(request.startAt()), Timestamp.from(request.endAt()), "SCHEDULED");
            Long auctionId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            jdbc.update("INSERT INTO auction_status_log(auction_id,from_status,to_status,reason) VALUES(?,NULL,'SCHEDULED','PUBLISHED')", auctionId);
            jdbc.update("INSERT INTO outbox_event(aggregate_id,event_type,payload,available_at,status) VALUES(?,'AUCTION_END',? ,?,'PENDING')",
                    auctionId, "{\"auctionId\":" + auctionId + "}", Timestamp.from(request.endAt()));
            return auctionId;
        });
        return detail(id);
    }

    public List<AuctionView> list(Long campusId, String status) {
        String sql = "SELECT * FROM auction WHERE (? IS NULL OR campus_id=?) AND (? IS NULL OR status=?) ORDER BY end_at,auction_id";
        return jdbc.query(sql, (rs, row) -> auction(rs), campusId, campusId, status, status);
    }

    public AuctionView detail(long auctionId) {
        AuctionView cached = cache.get(auctionId);
        if (cached != null) return cached;
        metrics.counter("auction.detail.db.query").increment();
        AuctionView result = jdbc.query("SELECT * FROM auction WHERE auction_id=?", rs -> rs.next() ? auction(rs) : null, auctionId);
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "auction not found");
        cache.put(result);
        return result;
    }

    public void refreshCache(long auctionId) {
        AuctionView current = jdbc.query("SELECT * FROM auction WHERE auction_id=?", rs -> rs.next() ? auction(rs) : null, auctionId);
        if (current != null) cache.put(current);
    }

    public boolean reconcileCache(long auctionId) {
        AuctionView current = jdbc.query("SELECT * FROM auction WHERE auction_id=?", rs -> rs.next() ? auction(rs) : null, auctionId);
        if (current == null) return false;
        AuctionView cached = cache.get(auctionId);
        if (cached == null || cached.version() != current.version()) {
            cache.put(current);
            return true;
        }
        return false;
    }

    public BidResult bid(long auctionId, long userId, UUID requestId, AuctionController.BidRequest request) {
        metrics.counter("auction.bid.received").increment();
        BidResult result;
        try {
            result = transactions.execute(status -> {
                AuctionView current = detail(auctionId);
                if (current.sellerId() == userId) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "seller cannot bid");
                String digest = auctionId + ":" + request.amountCents() + ":" + request.expectedVersion();
                jdbc.update("INSERT INTO bid_request(user_id,request_id,auction_id,request_digest,state) VALUES(?,?,?,?,'PROCESSING')",
                        userId, requestId.toString(), auctionId, digest);
                int changed = jdbc.update("UPDATE auction SET current_price_cents=?,leader_user_id=?,version=version+1,status='LIVE',updated_at=CURRENT_TIMESTAMP(3) WHERE auction_id=? AND campus_id=? AND status IN ('SCHEDULED','LIVE') AND start_at<=CURRENT_TIMESTAMP(3) AND end_at>CURRENT_TIMESTAMP(3) AND version=? AND current_price_cents+min_increment_cents<=?",
                        request.amountCents(), userId, auctionId, current.campusId(), request.expectedVersion(), request.amountCents());
                if (changed != 1) {
                    metrics.counter("auction.bid.cas.conflict").increment();
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "auction changed, closed, or bid is below minimum");
                }
                long version = request.expectedVersion() + 1;
                jdbc.update("INSERT INTO bid_record(auction_id,campus_id,user_id,request_id,amount_cents,version) VALUES(?,?,?,?,?,?)",
                        auctionId, current.campusId(), userId, requestId.toString(), request.amountCents(), version);
                jdbc.update("UPDATE bid_request SET state='SUCCEEDED',result_version=?,result_amount_cents=?,completed_at=CURRENT_TIMESTAMP(3) WHERE user_id=? AND request_id=?",
                        version, request.amountCents(), userId, requestId.toString());
                jdbc.update("INSERT INTO outbox_event(aggregate_id,event_type,payload,available_at,status) VALUES(?,'BID_ACCEPTED',?,CURRENT_TIMESTAMP(3),'PENDING')",
                        auctionId, "{\"auctionId\":" + auctionId + ",\"version\":" + version + "}");
                return new BidResult(requestId, "SUCCEEDED", request.amountCents(), version);
            });
        } catch (DuplicateKeyException duplicate) {
            return requestResult(userId, requestId, auctionId, request.amountCents(), request.expectedVersion());
        }
        refreshCache(auctionId);
        metrics.counter("auction.bid.accepted").increment();
        return result;
    }

    public BidResult requestResult(long userId, UUID requestId) {
        return requestResult(userId, requestId, null, null, null);
    }

    private BidResult requestResult(long userId, UUID requestId, Long auctionId, Long amount, Long expectedVersion) {
        return jdbc.query("SELECT auction_id,request_digest,state,result_version,result_amount_cents FROM bid_request WHERE user_id=? AND request_id=?",
                rs -> {
                    if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "request not found");
                    String expectedDigest = auctionId == null ? null : auctionId + ":" + amount + ":" + expectedVersion;
                    if (expectedDigest != null && !expectedDigest.equals(rs.getString("request_digest")))
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "request id reused with different parameters");
                    return new BidResult(requestId, rs.getString("state"), rs.getLong("result_amount_cents"), rs.getLong("result_version"));
                }, userId, requestId.toString());
    }

    public List<BidView> bids(long auctionId) {
        return jdbc.query("SELECT user_id,amount_cents,version,created_at FROM bid_record WHERE auction_id=? ORDER BY version DESC LIMIT 100",
                (rs, row) -> new BidView(rs.getLong("user_id"), rs.getLong("amount_cents"), rs.getLong("version"), rs.getTimestamp("created_at").toInstant()), auctionId);
    }

    private static AuctionView auction(ResultSet rs) throws SQLException {
        return new AuctionView(rs.getLong("auction_id"), rs.getLong("campus_id"), rs.getLong("seller_id"), rs.getString("title"), rs.getString("description"), rs.getLong("starting_price_cents"), rs.getLong("current_price_cents"), rs.getLong("min_increment_cents"), (Long) rs.getObject("leader_user_id"), rs.getTimestamp("start_at").toInstant(), rs.getTimestamp("end_at").toInstant(), rs.getString("status"), rs.getLong("version"));
    }

    public record AuctionView(long auctionId, long campusId, long sellerId, String title, String description,
                              long startingPriceCents, long currentPriceCents, long minIncrementCents,
                              Long leaderUserId, Instant startAt, Instant endAt, String status, long version) {}
    public record BidView(long userId, long amountCents, long version, Instant createdAt) {}
    public record BidResult(UUID requestId, String state, long amountCents, long version) {}
}
