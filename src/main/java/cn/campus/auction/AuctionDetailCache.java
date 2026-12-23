package cn.campus.auction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import io.micrometer.core.instrument.MeterRegistry;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class AuctionDetailCache {
    private static final Logger log = LoggerFactory.getLogger(AuctionDetailCache.class);
    private static final long TTL_SECONDS = 300;
    private static final long TTL_JITTER_SECONDS = 30;
    private static final long REFRESH_WINDOW_SECONDS = 60;
    private static final Duration NOT_FOUND_TTL = Duration.ofSeconds(30);
    private static final String NOT_FOUND = "NOT_FOUND";
    private static final DefaultRedisScript<Long> WRITE_NOT_FOUND = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1], KEYS[2]) == 0 then
              redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
              return 1
            end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> VERSIONED_WRITE = new DefaultRedisScript<>("""
            local latestVersion = redis.call('GET', KEYS[2])
            if latestVersion and tonumber(latestVersion) > tonumber(ARGV[1]) then
              return 0
            end
            redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            redis.call('SET', KEYS[2], ARGV[1])
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final boolean enabled;

    public AuctionDetailCache(StringRedisTemplate redis, ObjectMapper mapper, MeterRegistry metrics,
                              @Value("${auction.cache.enabled:true}") boolean enabled) {
        this.redis = redis;
        this.mapper = mapper;
        this.metrics = metrics;
        this.enabled = enabled;
    }

    record Entry(AuctionService.AuctionView auction, long refreshAfterMillis) {
        boolean needsRefresh() {
            return auction != null && System.currentTimeMillis() >= refreshAfterMillis;
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    Entry get(long auctionId) {
        if (!enabled) return null;
        try {
            String value = redis.opsForValue().get(key(auctionId));
            metrics.counter(value == null ? "auction.cache.miss" : "auction.cache.hit").increment();
            if (value == null) return null;
            if (NOT_FOUND.equals(value)) return new Entry(null, 0);
            JsonNode json = mapper.readTree(value);
            if (json.has("refreshAfterMillis")) return mapper.treeToValue(json, Entry.class);
            // Entries written before logical expiry was introduced can be refreshed on access.
            return new Entry(mapper.treeToValue(json, AuctionService.AuctionView.class), 0);
        } catch (Exception exception) {
            metrics.counter("auction.cache.failure", "operation", "read").increment();
            log.warn("auction detail cache read failed auctionId={}", auctionId, exception);
            return null;
        }
    }

    public void put(AuctionService.AuctionView auction) {
        if (!enabled) return;
        try {
            long ttlSeconds = TTL_SECONDS + ThreadLocalRandom.current()
                    .nextLong(-TTL_JITTER_SECONDS, TTL_JITTER_SECONDS + 1);
            long refreshAfter = System.currentTimeMillis() + Duration.ofSeconds(ttlSeconds - REFRESH_WINDOW_SECONDS).toMillis();
            String value = mapper.writeValueAsString(new Entry(auction, refreshAfter));
            redis.execute(VERSIONED_WRITE, List.of(key(auction.auctionId()), versionKey(auction.auctionId())),
                    Long.toString(auction.version()), value, Long.toString(ttlSeconds));
        } catch (Exception exception) {
            metrics.counter("auction.cache.failure", "operation", "write").increment();
            log.warn("auction detail cache write failed auctionId={}", auction.auctionId(), exception);
        }
    }

    void putNotFound(long auctionId) {
        if (!enabled) return;
        try {
            redis.execute(WRITE_NOT_FOUND, List.of(key(auctionId), versionKey(auctionId)),
                    NOT_FOUND, Long.toString(NOT_FOUND_TTL.toSeconds()));
        } catch (Exception exception) {
            metrics.counter("auction.cache.failure", "operation", "write").increment();
            log.warn("auction detail negative cache write failed auctionId={}", auctionId, exception);
        }
    }

    public void evict(long auctionId) {
        if (!enabled) return;
        try {
            redis.delete(key(auctionId));
        } catch (Exception exception) {
            metrics.counter("auction.cache.failure", "operation", "evict").increment();
            log.warn("auction detail cache eviction failed auctionId={}", auctionId, exception);
        }
    }

    private static String key(long auctionId) {
        return "auction:" + auctionId + ":detail";
    }

    private static String versionKey(long auctionId) {
        return "auction:" + auctionId + ":version";
    }
}
