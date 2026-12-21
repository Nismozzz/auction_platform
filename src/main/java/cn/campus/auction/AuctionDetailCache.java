package cn.campus.auction;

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

@Component
public class AuctionDetailCache {
    private static final Logger log = LoggerFactory.getLogger(AuctionDetailCache.class);
    private static final Duration TTL = Duration.ofSeconds(300);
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

    public AuctionService.AuctionView get(long auctionId) {
        if (!enabled) return null;
        try {
            String value = redis.opsForValue().get(key(auctionId));
            metrics.counter(value == null ? "auction.cache.miss" : "auction.cache.hit").increment();
            return value == null ? null : mapper.readValue(value, AuctionService.AuctionView.class);
        } catch (Exception exception) {
            metrics.counter("auction.cache.failure", "operation", "read").increment();
            log.warn("auction detail cache read failed auctionId={}", auctionId, exception);
            return null;
        }
    }

    public void put(AuctionService.AuctionView auction) {
        if (!enabled) return;
        try {
            String value = mapper.writeValueAsString(auction);
            redis.execute(VERSIONED_WRITE, List.of(key(auction.auctionId()), versionKey(auction.auctionId())),
                    Long.toString(auction.version()), value, Long.toString(TTL.toSeconds()));
        } catch (Exception exception) {
            metrics.counter("auction.cache.failure", "operation", "write").increment();
            log.warn("auction detail cache write failed auctionId={}", auction.auctionId(), exception);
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
