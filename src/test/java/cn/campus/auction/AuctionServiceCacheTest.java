package cn.campus.auction;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuctionServiceCacheTest {
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final TestCache cache = new TestCache();
    private volatile Supplier<AuctionService.AuctionView> load = () -> view(1);
    private final JdbcTemplate jdbc = new JdbcTemplate() {
        @Override
        @SuppressWarnings("unchecked")
        public <T> T query(String sql, ResultSetExtractor<T> extractor, Object... args) {
            return (T) load.get();
        }
    };
    private final AuctionService service = new AuctionService(jdbc, new TransactionTemplate(), cache, metrics);

    @AfterEach
    void stopWorker() {
        service.stopDetailRefresher();
    }

    @Test
    void invalidIdsSkipTheDatabaseAndMissingIdsAreCached() {
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class,
                () -> service.detail(0)).getStatusCode());
        load = () -> null;
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                    () -> service.detail(1)).getStatusCode());
        }
        assertEquals(1, databaseQueries());
    }

    @Test
    void concurrentMissesForOneIdShareOneDatabaseQuery() throws Exception {
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        load = () -> {
            reading.countDown();
            await(release);
            return view(1);
        };
        try (var callers = Executors.newFixedThreadPool(8)) {
            var results = new ArrayList<Future<AuctionService.AuctionView>>();
            for (int i = 0; i < 8; i++) results.add(callers.submit(() -> service.detail(1)));
            try {
                await(reading);
                await(cache.initialMisses);
            } finally {
                release.countDown();
            }
            for (var result : results) assertEquals(1, result.get(5, TimeUnit.SECONDS).version());
        }
        assertEquals(1, databaseQueries());
    }

    @Test
    void logicallyExpiredReadsReturnOldValueWhileOneRefreshRuns() {
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        cache.entries.put(1L, new AuctionDetailCache.Entry(view(1), 0));
        load = () -> {
            reading.countDown();
            await(release);
            return view(2);
        };

        assertEquals(1, service.detail(1).version());
        try {
            await(reading);
            assertEquals(1, service.detail(1).version());
            assertEquals(1, service.detail(1).version());
        } finally {
            release.countDown();
        }
        await(cache.written);
        assertEquals(2, service.detail(1).version());
        assertEquals(1, databaseQueries());
    }

    private double databaseQueries() {
        return metrics.counter("auction.detail.db.query").count();
    }

    private static AuctionService.AuctionView view(long version) {
        return new AuctionService.AuctionView(1, 1, 1, "title", "description",
                100, 100, 1, null, Instant.EPOCH, Instant.EPOCH.plusSeconds(60), "LIVE", version);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for cache test");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private final class TestCache extends AuctionDetailCache {
        private final Map<Long, Entry> entries = new ConcurrentHashMap<>();
        private final CountDownLatch initialMisses = new CountDownLatch(9);
        private final CountDownLatch written = new CountDownLatch(1);

        private TestCache() {
            super(new StringRedisTemplate(), new ObjectMapper(), metrics, true);
        }

        @Override
        Entry get(long auctionId) {
            Entry entry = entries.get(auctionId);
            if (entry == null) initialMisses.countDown();
            return entry;
        }

        @Override
        public void put(AuctionService.AuctionView auction) {
            entries.put(auction.auctionId(), new Entry(auction, Long.MAX_VALUE));
            written.countDown();
        }

        @Override
        void putNotFound(long auctionId) {
            entries.putIfAbsent(auctionId, new Entry(null, 0));
        }
    }
}
