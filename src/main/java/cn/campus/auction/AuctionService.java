package cn.campus.auction;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Service
public class AuctionService {
    private static final Logger log = LoggerFactory.getLogger(AuctionService.class);

    private final ConcurrentHashMap<Long, DetailLock> detailLocks = new ConcurrentHashMap<>();
    private final Set<Long> pendingRefreshes = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor detailRefresher = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64),
            task -> new Thread(task, "auction-detail-refresh"));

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
        // The ID may have been queried and negatively cached before publication.
        AuctionView published = requireAuction(queryDetail(id));
        cache.put(published);
        return published;
    }

    public List<AuctionView> list(Long campusId, String status) {
        var sql = new StringBuilder("SELECT * FROM auction WHERE 1=1");
        var args = new ArrayList<>();
        if (campusId != null) {
            sql.append(" AND campus_id=?");
            args.add(campusId);
        }
        if (status != null) {
            sql.append(" AND status=?");
            args.add(status);
        }
        sql.append(" ORDER BY end_at,auction_id");
        return jdbc.query(sql.toString(), (rs, row) -> auction(rs), args.toArray());
    }

    public AuctionPage page(long campusId, String status, String query, Long participant, int limit, String cursor) {
        if (limit < 1 || limit > 100 || (query != null && query.length() > 160)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid page size or search term");
        }
        var sql = new StringBuilder("""
                SELECT auction_id,campus_id,title,LEFT(description,80) AS summary,
                       current_price_cents,min_increment_cents,leader_user_id,end_at,status
                FROM auction WHERE campus_id=?
                """);
        var args = new ArrayList<>();
        args.add(campusId);
        if ("OPEN".equals(status)) {
            sql.append(" AND status IN ('SCHEDULED','LIVE')");
        } else if ("ENDED".equals(status)) {
            sql.append(" AND status NOT IN ('SCHEDULED','LIVE')");
        } else if (status != null) {
            sql.append(" AND status=?");
            args.add(status);
        }
        if (query != null && !query.isBlank()) {
            sql.append(" AND LOCATE(LOWER(?),LOWER(CONCAT(title,' ',description)))>0");
            args.add(query.strip());
        }
        if (cursor != null) {
            Cursor after = Cursor.parse(cursor);
            Timestamp endAt = Timestamp.from(after.endAt());
            sql.append(" AND (end_at>? OR (end_at=? AND auction_id>?))");
            args.add(endAt);
            args.add(endAt);
            args.add(after.auctionId());
        }
        String pageOrder = " ORDER BY end_at,auction_id LIMIT ?";
        if (participant == null) {
            sql.append(pageOrder);
        } else {
            String common = sql.toString();
            sql = new StringBuilder("SELECT * FROM ((")
                    .append(common).append(" AND seller_id=?").append(pageOrder)
                    .append(") UNION ALL (")
                    .append(common).append(" AND leader_user_id=? AND seller_id<>?").append(pageOrder)
                    .append(")) AS participant_page").append(pageOrder);
            var branchArgs = new ArrayList<>(args);
            args.add(participant);
            args.add(limit + 1);
            args.addAll(branchArgs);
            args.add(participant);
            args.add(participant);
            args.add(limit + 1);
        }
        args.add(limit + 1);
        List<AuctionCard> rows = jdbc.query(sql.toString(), (rs, row) -> new AuctionCard(
                rs.getLong("auction_id"), rs.getLong("campus_id"), rs.getString("title"), rs.getString("summary"),
                rs.getLong("current_price_cents"), rs.getLong("min_increment_cents"),
                (Long) rs.getObject("leader_user_id"), rs.getTimestamp("end_at").toInstant(), rs.getString("status")),
                args.toArray());
        if (rows.size() <= limit) return new AuctionPage(rows, null);
        AuctionCard last = rows.get(limit - 1);
        return new AuctionPage(rows.subList(0, limit), last.endAt().toEpochMilli() + "-" + last.auctionId());
    }

    private record Cursor(Instant endAt, long auctionId) {
        static Cursor parse(String value) {
            try {
                String[] parts = value.split("-", -1);
                if (parts.length != 2) throw new IllegalArgumentException();
                long millis = Long.parseLong(parts[0]);
                long id = Long.parseLong(parts[1]);
                if (millis < 0 || millis > 2_147_483_647_999L || id < 1) throw new IllegalArgumentException();
                return new Cursor(Instant.ofEpochMilli(millis), id);
            } catch (IllegalArgumentException | DateTimeException invalid) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid auction cursor");
            }
        }
    }

    public record AuctionCard(long auctionId, long campusId, String title, String summary,
                              long currentPriceCents, long minIncrementCents, Long leaderUserId,
                              Instant endAt, String status) {}
    public record AuctionPage(List<AuctionCard> items, String nextCursor) {}

    public AuctionView detail(long auctionId) {
        if (auctionId <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid auction id");
        if (!cache.isEnabled()) return requireAuction(queryDetail(auctionId));

        AuctionDetailCache.Entry cached = cache.get(auctionId);
        if (cached != null) return serveCached(auctionId, cached);

        return withDetailLock(auctionId, () -> {
            AuctionDetailCache.Entry rechecked = cache.get(auctionId);
            if (rechecked != null) return serveCached(auctionId, rechecked);

            AuctionView result = queryDetail(auctionId);
            if (result == null) cache.putNotFound(auctionId);
            else cache.put(result);
            return requireAuction(result);
        });
    }

    private AuctionView serveCached(long auctionId, AuctionDetailCache.Entry cached) {
        if (cached.needsRefresh()) scheduleDetailRefresh(auctionId);
        return requireAuction(cached.auction());
    }

    private void scheduleDetailRefresh(long auctionId) {
        if (!pendingRefreshes.add(auctionId)) return;
        try {
            detailRefresher.execute(() -> {
                try {
                    withDetailLock(auctionId, () -> {
                        AuctionDetailCache.Entry latest = cache.get(auctionId);
                        if (latest == null || latest.needsRefresh()) {
                            AuctionView current = queryDetail(auctionId);
                            if (current != null) cache.put(current);
                        }
                        return null;
                    });
                } catch (RuntimeException exception) {
                    log.warn("auction detail background refresh failed auctionId={}", auctionId, exception);
                } finally {
                    pendingRefreshes.remove(auctionId);
                }
            });
        } catch (RejectedExecutionException rejected) {
            pendingRefreshes.remove(auctionId);
        }
    }

    @PreDestroy
    void stopDetailRefresher() {
        detailRefresher.shutdownNow();
    }

    private <T> T withDetailLock(long auctionId, Supplier<T> action) {
        DetailLock entry = detailLocks.compute(auctionId, (id, existing) -> {
            DetailLock lock = existing == null ? new DetailLock() : existing;
            lock.users++;
            return lock;
        });
        entry.lock.lock();
        try {
            return action.get();
        } finally {
            entry.lock.unlock();
            detailLocks.compute(auctionId, (id, existing) -> --entry.users == 0 ? null : entry);
        }
    }

    private static final class DetailLock {
        private final ReentrantLock lock = new ReentrantLock();
        // Updated only inside ConcurrentHashMap.compute for this auction ID.
        private int users;
    }

    private AuctionView queryDetail(long auctionId) {
        metrics.counter("auction.detail.db.query").increment();
        return findAuction(auctionId);
    }

    private AuctionView findAuction(long auctionId) {
        return jdbc.query("SELECT * FROM auction WHERE auction_id=?", rs -> rs.next() ? auction(rs) : null, auctionId);
    }

    private static AuctionView requireAuction(AuctionView result) {
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "auction not found");
        return result;
    }

    public void refreshCache(long auctionId) {
        AuctionView current = findAuction(auctionId);
        if (current != null) cache.put(current);
    }

    public boolean reconcileCache(long auctionId) {
        AuctionView current = findAuction(auctionId);
        if (current == null) return false;
        AuctionDetailCache.Entry cached = cache.get(auctionId);
        if (cached == null || cached.auction() == null || cached.auction().version() != current.version()) {
            cache.put(current);
            return true;
        }
        return false;
    }

    public BidResult bid(long auctionId, long userId, UUID requestId, AuctionController.BidRequest request) {
        metrics.counter("auction.bid.received").increment();
        BidResult result;
        try {
            AuctionView current = detail(auctionId);
            if (current.sellerId() == userId) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "seller cannot bid");
            result = transactions.execute(status -> {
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
