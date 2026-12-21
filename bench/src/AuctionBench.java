import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

public final class AuctionBench {
    private static final long SELLER = 1001;
    private static final long BUYER = 2001;
    private static final String AUCTIONS = "/api/auctions";
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
    private final String base;
    private final String run;
    private final List<String> stages = new ArrayList<>();

    private AuctionBench(String base, String run) {
        URI uri = URI.create(base);
        if (!"http".equals(uri.getScheme()) || !List.of("localhost", "127.0.0.1").contains(uri.getHost())
                || uri.getUserInfo() != null || !uri.getPath().isEmpty()
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("Use an explicit local HTTP origin such as http://127.0.0.1:8080");
        }
        this.base = base;
        this.run = run;
    }

    public static void main(String[] args) throws Exception {
        var bench = new AuctionBench(args[0], args[1]);
        var report = new BenchReport(bench.run, bench.base, args[4]);
        System.out.println("run=" + bench.run);
        try {
            int peak = Integer.parseInt(args[2]);
            int seconds = Integer.parseInt(args[3]);
            int maxPeak = args.length > 6 && args[6].equals("s1-spike") ? 2000 : 1000;
            require(peak >= 2 && peak <= maxPeak && seconds >= 1 && seconds <= 120, "invalid benchmark settings");
            if (args.length == 6) bench.execute(peak, seconds);
            else bench.scenario(args[6], peak, seconds, Integer.parseInt(args[7]), Integer.parseInt(args[8]));
        } catch (Exception | AssertionError failure) {
            report.failure = failure.toString();
            throw failure;
        } finally {
            report.write(Path.of(args[5]), bench.stages);
        }
    }

    private void execute(int peak, int seconds) throws Exception {
        require(peak >= 2 && peak <= 1000 && seconds >= 1 && seconds <= 120, "invalid benchmark settings");
        Instant end = Instant.now().plusSeconds(900);
        long warmup = seed("warmup", end);
        for (int i = 0; i < 20; i++) {
            require(bid(warmup, BUYER, UUID.randomUUID(), 1100 + i * 100L, i).code == 200, "warmup bid failed");
        }

        long hotspot = seed("hotspot", end);
        var hot = burst("热点同版本", peak, i -> bid(hotspot, BUYER + i, UUID.randomUUID(), 1100, 0));
        require(hot.count(200) == 1 && hot.count(409) == peak - 1, "expected one hotspot winner");

        long replay = seed("replay", end);
        UUID request = UUID.randomUUID();
        var repeated = burst("同键并发重放", peak, i -> bid(replay, BUYER, request, 1100, 0));
        require(repeated.count(200) == peak
                && repeated.samples().stream().map(Reply::body).distinct().count() == 1, "replay result changed");
        require(bid(replay, BUYER, request, 1200, 0).code == 409, "changed payload must conflict");

        for (int concurrency : new int[] {Math.max(1, peak / 4), Math.max(1, peak / 2), peak}) {
            var ids = new ArrayList<Long>();
            for (int i = 0; i < Math.min(concurrency, 8); i++) {
                ids.add(seed("ramp-" + concurrency + "-" + i, end));
            }
            var stage = parallel("多竞拍阶梯", concurrency, TimeUnit.SECONDS.toNanos(seconds), i -> {
                long id = ids.get(i % ids.size());
                var detail = send(AUCTIONS + "/" + id, BUYER + i, null, null);
                if (detail.code != 200) return detail;
                return bid(id, BUYER + i, UUID.randomUUID(), number(detail.body, "currentPriceCents") + 100,
                        number(detail.body, "version"));
            });
            require(stage.count(200) > 0 && stage.count(200) + stage.count(409) == stage.samples().size(),
                    "unexpected status in ramp");
        }

        Instant cutoff = Instant.now().plusSeconds(5);
        long expiry = seed("expiry", cutoff);
        require(bid(expiry, BUYER, UUID.randomUUID(), 1100, 0).code == 200, "initial expiry bid failed");
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), cutoff).toMillis()) + 500);
        var late = burst("截止后出价", peak, i -> bid(expiry, BUYER + i, UUID.randomUUID(), 1200, 1));
        require(late.count(409) == peak, "late bid must be rejected");
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < until) {
            var detail = send(AUCTIONS + "/" + expiry, BUYER, null, null);
            if (detail.body.contains("\"ENDED_AWAITING_PAYMENT\"")) return;
            Thread.sleep(200);
        }
        throw new AssertionError("expiry worker did not close the auction");
    }

    private void scenario(String mode, int peak, int seconds, int size, int warmupSeconds) throws Exception {
        Instant end = Instant.now().plusSeconds(3600);
        switch (mode) {
            case "s1" -> {
                long auction = seed("hotspot", end);
                for (int version = 0; version < 5; version++) {
                    int expected = version;
                    var stage = burst("S1 同版本 第 " + (version + 1) + " 轮", peak,
                            i -> bid(auction, BUYER + i, UUID.randomUUID(), 1100 + expected * 100L, expected));
                    require(stage.count(200) == 1 && stage.count(409) == peak - 1, "expected one winner per version");
                }
                long replay = seed("replay", end);
                UUID key = UUID.randomUUID();
                var stage = burst("S1 同键重放", peak, i -> bid(replay, BUYER, key, 1100, 0));
                require(stage.count(200) == peak && stage.samples().stream().map(Reply::body).distinct().count() == 1,
                        "same request must replay one result");
                require(bid(replay, BUYER, key, 1200, 0).code == 409, "different payload must conflict");
            }
            case "s1-spike" -> spike(peak, size, end);
            case "s2", "s2-capacity" -> {
                var ids = seedGroup("list", size, end);
                long campus = listCampus();
                String path = AUCTIONS + "?campusId=" + campus + "&status=SCHEDULED";
                Reply first = send(path, BUYER, null, null);
                require(first.code == 200 && occurrences(first.body, "auctionId") == ids.size(), "incorrect list size");
                int[] levels = java.util.stream.IntStream.of(Math.max(1, peak / 16), Math.max(1, peak / 8),
                        Math.max(1, peak / 4), Math.max(1, peak / 2), peak).distinct().toArray();
                if (mode.equals("s2-capacity")) {
                    capacity(path, size, peak, seconds, warmupSeconds);
                    return;
                }
                for (int concurrency : levels) {
                    IntFunction<Reply> query = i -> send(path, BUYER, null, null);
                    warmup(concurrency, warmupSeconds, query);
                    var stage = parallel("S2 列表", concurrency, TimeUnit.SECONDS.toNanos(seconds), query);
                    allOk(stage);
                }
                Reply last = send(path, BUYER, null, null);
                require(last.code == 200 && occurrences(last.body, "auctionId") == size, "list size changed");
            }
            case "s3-read-uniform", "s3-read-hot", "s3-mixed-uniform", "s3-mixed-hot" -> {
                var ids = seedGroup(mode, size, end);
                boolean hot = mode.endsWith("-hot");
                boolean mixed = mode.contains("-mixed-");
                var reads = new java.util.concurrent.atomic.LongAdder();
                var writes = new java.util.concurrent.atomic.LongAdder();
                var conflicts = new java.util.concurrent.atomic.LongAdder();
                var stale = new java.util.concurrent.atomic.LongAdder();
                var detailFailures = new java.util.concurrent.atomic.LongAdder();
                var sequence = new java.util.concurrent.atomic.AtomicLong();
                IntFunction<Reply> operation = i -> {
                    long step = sequence.getAndIncrement();
                    boolean write = mixed && step % 10 == 0;
                    boolean hotKey = hot && (write ? step / 10 % 10 < 8 : step % 10 <= 8);
                    long id = ids.get(hotKey ? 0 : (int) ((step / 10 + step % 10) % ids.size()));
                    Reply detail = send(AUCTIONS + "/" + id, BUYER, null, null);
                    if (detail.code != 200) {
                        detailFailures.increment();
                        return detail;
                    }
                    reads.increment();
                    if (!write) return detail;
                    long version = number(detail.body, "version");
                    Reply result = bid(id, BUYER + i, UUID.randomUUID(),
                            number(detail.body, "currentPriceCents") + 100, version);
                    if (result.code == 200) {
                        writes.increment();
                        Reply after = send(AUCTIONS + "/" + id, BUYER, null, null);
                        if (after.code != 200) {
                            detailFailures.increment();
                            return after;
                        }
                        reads.increment();
                        if (number(after.body, "version") < version + 1) stale.increment();
                    }
                    if (result.code == 409) conflicts.increment();
                    return result;
                };
                var clear = new ArrayList<>(List.of("docker", "compose", "-p", "auction-bench", "-f",
                        "bench/compose.yml", "exec", "-T", "redis", "redis-cli", "DEL"));
                ids.forEach(id -> clear.add("auction:" + id + ":detail"));
                require(new ProcessBuilder(clear).inheritIO().start().waitFor() == 0, "cold cache fixture failed");
                var cold = burst(mode + " 首次读取", Math.min(peak, size),
                        i -> send(AUCTIONS + "/" + ids.get(i), BUYER, null, null));
                allOk(cold);
                warmup(peak, warmupSeconds, operation);
                reads.reset();
                writes.reset();
                conflicts.reset();
                stale.reset();
                detailFailures.reset();
                double[] before = cacheCounters();
                var stage = parallel(mode, peak, TimeUnit.SECONDS.toNanos(seconds), operation);
                double[] after = cacheCounters();
                double hits = after[0] - before[0];
                double lookups = hits + after[1] - before[1];
                System.out.printf(java.util.Locale.ROOT,
                        "METRIC Redis 命中=%.0f，查找=%.0f，命中率=%s，缓存失败=%.0f，详情路径 DB 查询=%.0f，每千次详情成功触发查询=%.1f，实际出价成功/秒=%.1f%n",
                        hits, lookups, lookups == 0 ? "N/A" : "%.2f%%".formatted(100 * hits / lookups),
                        after[3] - before[3], after[2] - before[2],
                        reads.sum() == 0 ? 0 : 1000 * (after[2] - before[2]) / reads.sum(),
                        writes.sum() / (stage.nanos() / 1e9));
                require(detailFailures.sum() == 0 && stage.count(200) > 0
                                && stage.count(200) + (mixed ? stage.count(409) : 0) == stage.samples().size(),
                        "unexpected cache workload status");
                require(!mixed || writes.sum() > 0, "mixed workload requires successful writes");
                System.out.printf("详情成功=%d，成功出价=%d，冲突=%d，写后低于已提交版本=%d%n",
                        reads.sum(), writes.sum(), conflicts.sum(), stale.sum());
                for (long id : ids) {
                    Reply detail = send(AUCTIONS + "/" + id, BUYER, null, null);
                    require(detail.code == 200, "cache convergence check failed");
                    System.out.printf("DETAIL %d %d%n", id, number(detail.body, "version"));
                }
                require(stale.sum() == 0, "read after successful bid returned an older version");
            }
            case "s4" -> funds(peak, size, Long.parseLong(System.getenv("BENCH_WALLET_BASE")));
            case "s5" -> expiry(peak, size);
            case "s4-race" -> {
                long trade = Long.parseLong(argsEnv("BENCH_RACE_TRADE"));
                long buyer = Long.parseLong(argsEnv("BENCH_RACE_BUYER"));
                long seller = Long.parseLong(argsEnv("BENCH_RACE_SELLER"));
                Instant at = Instant.parse(argsEnv("BENCH_RACE_AT"));
                var stage = burst("S4 支付与到期竞争", peak, i -> {
                    java.util.concurrent.locks.LockSupport.parkNanos(
                            Math.max(0, Duration.between(Instant.now(), at.plusMillis((i % 3 - 1) * 30)).toNanos()));
                    return trade(trade, buyer, "pay");
                });
                require(stage.count(200) + stage.count(409) == peak, "payment race returned unexpected status");
                if (stage.count(200) > 0) {
                    require(trade(trade, buyer, "handoff/confirm").code == 200 &&
                            trade(trade, seller, "handoff/confirm").code == 200, "race winner could not settle");
                }
            }
            case "s6-seed" -> {
                long id = seed("recovery", Instant.now().plusSeconds(35));
                require(bid(id, BUYER, UUID.randomUUID(), 1100, 0).code == 200, "recovery fixture bid failed");
                seed("recovery-replay", end);
                System.out.println("AUCTION " + id);
            }
            default -> throw new IllegalArgumentException("unknown scenario " + mode);
        }
    }

    private static int[] tiers(int peak, int... presets) {
        return java.util.stream.IntStream.concat(
                java.util.Arrays.stream(presets).filter(level -> level < peak),
                java.util.stream.IntStream.of(peak)).toArray();
    }

    private void spike(int peak, int rounds, Instant end) throws Exception {
        boolean allPassed = true;
        for (int concurrency : tiers(peak, 128, 500, 1000)) {
            for (int round = 1; round <= rounds; round++) {
                long auction = seed("spike-" + concurrency + "-" + round, end);
                UUID[] keys = new UUID[concurrency];
                for (int i = 0; i < concurrency; i++) keys[i] = UUID.randomUUID();
                // Establish reusable connections before the release barrier.
                allOk(parallel("S1 预热 " + concurrency + " / " + round, Math.min(32, concurrency), 0,
                        i -> send(AUCTIONS + "/" + auction, BUYER + i, null, null)));
                long[] before = bidTraffic();
                Instant started = Instant.now();
                var stage = burst("S1 尖峰 " + concurrency + " / " + round, concurrency,
                        i -> bid(auction, BUYER + i, keys[i], 1100, 0));
                // Samples are merged in worker index order. Save ambiguous results for SQL lookup.
                for (int i = 0; i < concurrency; i++) {
                    int code = stage.samples().get(i).code();
                    if (code == 0 || code >= 500) {
                        System.out.printf("UNKNOWN %d %d %s %d%n", auction, BUYER + i, keys[i], code);
                    }
                }
                long[] after = bidTraffic();
                long received = after[0] - before[0];
                long completed = after[1] - before[1];
                boolean passed = stage.count(200) == 1 && stage.count(409) == concurrency - 1
                        && received == concurrency && completed == concurrency;
                allPassed &= passed;
                System.out.printf("SPIKE | %d | %d | %d | %d | %d | %s | %s | %s |%n",
                        concurrency, round, concurrency, received, completed, started, Instant.now(), passed ? "通过" : "失败");
            }
        }
        require(allPassed, "spike HTTP acceptance failed; see spike summaries and SQL audit");
    }

    private long[] bidTraffic() {
        Reply reply = send("/actuator/prometheus", BUYER, null, null);
        require(reply.code == 200, "server metrics unavailable");
        long completed = reply.body.lines().filter(line -> line.startsWith("http_server_requests_seconds_count{"))
                .filter(line -> line.contains("method=\"POST\"") && line.contains("uri=\"/api/auctions/{auctionId}/bids\""))
                .mapToLong(line -> (long) Double.parseDouble(line.strip().split("\\s+")[1])).sum();
        return new long[] {(long) counter(reply.body, "auction_bid_received_total"), completed};
    }

    private void capacity(String path, int size, int peak, int seconds, int warmupSeconds) throws Exception {
        double maxP99 = Double.parseDouble(argsEnv("BENCH_S2_P99_MS"));
        double maxErrors = Double.parseDouble(argsEnv("BENCH_S2_ERROR_PCT"));
        require(Double.isFinite(maxP99) && maxP99 > 0 && Double.isFinite(maxErrors)
                && maxErrors >= 0 && maxErrors <= 100, "invalid capacity SLO");
        int[] levels = tiers(peak, 50, 100, 200, 400);
        boolean[] passed = new boolean[levels.length];
        java.util.Arrays.fill(passed, true);
        IntFunction<Reply> query = i -> send(path, BUYER, null, null);
        for (int round = 1; round <= 3; round++) {
            for (int i = 0; i < levels.length; i++) {
                int concurrency = levels[i];
                assertList(path, size);
                warmup(concurrency, warmupSeconds, query);
                Instant started = Instant.now();
                var stage = parallel("S2 列表 第 " + round + " 轮", concurrency, TimeUnit.SECONDS.toNanos(seconds), query);
                Instant finished = Instant.now();
                double errors = 100.0 * (stage.samples().size() - stage.count(200)) / stage.samples().size();
                double p99 = stage.p99Millis();
                boolean ok = stage.count(200) > 0 && errors <= maxErrors && p99 <= maxP99;
                passed[i] &= ok;
                System.out.printf(java.util.Locale.ROOT, "CAPACITY | %d | %d | %.3f%% | %.2f | %s | %s | %s |%n",
                        round, concurrency, errors, p99, started, finished, ok ? "通过" : "超阈值");
            }
        }
        assertList(path, size);
        int highest = 0;
        for (int i = 0; i < levels.length && passed[i]; i++) highest = levels[i];
        System.out.printf(java.util.Locale.ROOT,
                "SLO P99 ≤ %.2f ms，非 HTTP 200 ≤ %.3f%%，三轮连续通过的最高已测并发 %s。%n",
                maxP99, maxErrors, highest == 0 ? "无" : Integer.toString(highest));
        require(highest > 0, "no consecutive capacity tier met the SLO across three rounds");
    }

    private void assertList(String path, int size) {
        Reply reply = send(path, BUYER, null, null);
        require(reply.code == 200 && occurrences(reply.body, "auctionId") == size,
                "list fixture count changed or HTTP failed: " + reply.code());
    }

    private static String argsEnv(String name) {
        return java.util.Objects.requireNonNull(System.getenv(name), name);
    }

    private double[] cacheCounters() {
        Reply reply = send("/actuator/prometheus", BUYER, null, null);
        require(reply.code == 200, "metrics unavailable");
        return new double[] {counter(reply.body, "auction_cache_hit_total"),
                counter(reply.body, "auction_cache_miss_total"), counter(reply.body, "auction_detail_db_query_total"),
                counter(reply.body, "auction_cache_failure_total")};
    }

    private static double counter(String metrics, String name) {
        return metrics.lines().filter(line -> line.startsWith(name + " ") || line.startsWith(name + "{"))
                .mapToDouble(line -> Double.parseDouble(line.strip().split("\\s+")[1])).sum();
    }

    private record FundOrder(long auction, long buyer, long seller, long price) {}

    private void funds(int peak, int size, long walletBase) throws Exception {
        int count = Math.min(size, peak);
        Instant cutoff = Instant.now().plusSeconds(15);
        var repeat = fundOrder("repeat", cutoff, walletBase, walletBase + 1, 1100);
        var race = fundOrder("race", cutoff, walletBase, walletBase + 1, 1100);
        var shared = new ArrayList<FundOrder>();
        var independent = new ArrayList<FundOrder>();
        for (int i = 0; i < count; i++) {
            shared.add(fundOrder("shared-" + i, cutoff, walletBase, walletBase + 1, 1100));
            independent.add(fundOrder("separate-" + i, cutoff, walletBase + 3 + i * 2L,
                    walletBase + 4 + i * 2L, 1100));
        }
        var shortFunds = List.of(fundOrder("short-0", cutoff, walletBase + 2, walletBase + 1, 60000),
                fundOrder("short-1", cutoff, walletBase + 2, walletBase + 1, 60000));
        var ids = new HashMap<Long, Long>();
        for (FundOrder order : List.of(repeat, race)) ids.put(order.auction(), awaitTrade(order));
        for (List<FundOrder> group : List.of(shared, independent, shortFunds)) {
            for (FundOrder order : group) ids.put(order.auction(), awaitTrade(order));
        }
        allOk(burst("S4 重复支付", peak, i -> trade(ids.get(repeat.auction()), repeat.buyer(), "pay")));
        var confirmations = burst("S4 同单重复交接", peak, i -> trade(ids.get(repeat.auction()),
                i % 2 == 0 ? repeat.buyer() : repeat.seller(), "handoff/confirm"));
        require(confirmations.count(200) >= 2 && confirmations.count(200) + confirmations.count(409) == peak,
                "unexpected duplicate confirmation response");
        settleGroup("共享钱包", shared, ids);
        settleGroup("独立钱包", independent, ids);
        var limited = burst("S4 共享钱包余额不足", shortFunds.size(), i -> {
            FundOrder order = shortFunds.get(i);
            return trade(ids.get(order.auction()), order.buyer(), "pay");
        });
        require(limited.count(200) == 1 && limited.count(409) == 1, "balance should cover exactly one order");
        for (FundOrder order : shortFunds) {
            long tradeId = ids.get(order.auction());
            if (findTrade(order).contains("PAID_AWAITING_HANDOFF")) {
                require(confirm(order, tradeId).code == 200, "funded order should settle");
            } else {
                System.out.println("EXPIRE " + tradeId);
            }
        }
        // The shell aligns this order's deadline and launches a dedicated payment probe.
        System.out.printf("RACE %d %d %d%n", ids.get(race.auction()), race.buyer(), race.seller());
    }

    private FundOrder fundOrder(String scenario, Instant cutoff, long buyer, long seller, long price) {
        long id = seed("fund-" + scenario, cutoff, seller);
        require(bid(id, buyer, UUID.randomUUID(), price, 0).code == 200, "fund fixture bid failed");
        return new FundOrder(id, buyer, seller, price);
    }

    private void settleGroup(String name, List<FundOrder> orders, Map<Long, Long> ids) throws Exception {
        allOk(burst("S4 " + name + "并行支付", orders.size(), i -> {
            FundOrder order = orders.get(i);
            return trade(ids.get(order.auction()), order.buyer(), "pay");
        }));
        allOk(burst("S4 " + name + "并行结算", orders.size(), i -> {
            FundOrder order = orders.get(i);
            return confirm(order, ids.get(order.auction()));
        }));
    }

    private Reply confirm(FundOrder order, long trade) {
        Reply first = trade(trade, order.buyer(), "handoff/confirm");
        return first.code == 200 ? trade(trade, order.seller(), "handoff/confirm") : first;
    }

    private void expiry(int peak, int size) throws Exception {
        Instant cutoff = Instant.now().plusSeconds(Math.max(8, size / 10));
        var ids = seedGroup("expiry-batch", size, cutoff);
        int sold = (size + 1) / 2;
        for (int start = 0; start < sold; start += peak) {
            int offset = start;
            allOk(burst("S5 到期前有效出价", Math.min(peak, sold - offset),
                    i -> bid(ids.get((offset + i) * 2), BUYER, UUID.randomUUID(), 1100, 0)));
        }
        Thread.sleep(Math.max(0, Duration.between(Instant.now(), cutoff).toMillis()) + 50);
        var late = burst("S5 截止后出价", peak,
                i -> bid(ids.get((i % sold) * 2), BUYER + i, UUID.randomUUID(), 1200, 1));
        require(late.count(409) == peak, "late bids must conflict");
    }

    private long awaitTrade(FundOrder order) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            String item = findTrade(order);
            if (item != null) return number(item, "tradeId");
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("missing trade for auction " + order.auction());
    }

    private String findTrade(FundOrder order) {
        Reply reply = send("/api/me/trades", order.buyer(), null, null);
        if (reply.code != 200) return null;
        for (String item : reply.body.split("(?<=\\}),\\s*(?=\\{)")) {
            if (item.contains("\"auctionId\"") && number(item, "auctionId") == order.auction()) return item;
        }
        return null;
    }

    private Reply trade(long id, long user, String action) {
        return send("/api/trades/" + id + "/" + action, user, null, "{}");
    }

    private long listCampus() {
        return 1_000_000L + Integer.toUnsignedLong(run.hashCode());
    }

    private List<Long> seedGroup(String prefix, int size, Instant cutoff) {
        var ids = new ArrayList<Long>();
        for (int i = 0; i < size; i++) ids.add(seed(prefix + "-" + i, cutoff));
        return ids;
    }

    private void warmup(int workers, int seconds, IntFunction<Reply> request) throws Exception {
        if (seconds == 0) return;
        parallel(null, workers, TimeUnit.SECONDS.toNanos(seconds), request);
    }

    private static long occurrences(String value, String field) {
        return Pattern.compile("\"" + field + "\"\\s*:").matcher(value).results().count();
    }

    private static void allOk(BenchReport.Stage stage) {
        require(!stage.samples().isEmpty() && stage.count(200) == stage.samples().size(), "unexpected HTTP response in " + stage.name());
    }

    private long seed(String scenario, Instant end) {
        return seed(scenario, end, SELLER);
    }

    private long seed(String scenario, Instant end, long seller) {
        String body = """
                {"campusId":%d,"title":"BENCH:%s:%s","description":"Local benchmark",
                 "startingPriceCents":1000,"minIncrementCents":100,"startAt":"%s","endAt":"%s"}
                """.formatted(scenario.startsWith("list-") ? listCampus() : 9999, run, scenario, Instant.now().minusSeconds(5), end);
        Reply reply = send(AUCTIONS, seller, null, body);
        require(reply.code == 201, "seed failed for " + scenario + ": HTTP " + reply.code);
        return number(reply.body, "auctionId");
    }

    private Reply bid(long auction, long buyer, UUID request, long cents, long version) {
        return send(AUCTIONS + "/" + auction + "/bids", buyer, request,
                "{\"amountCents\":%d,\"expectedVersion\":%d}".formatted(cents, version));
    }

    private BenchReport.Stage burst(String name, int workers, IntFunction<Reply> request) throws Exception {
        return parallel(name, workers, 0, request);
    }

    private BenchReport.Stage parallel(String name, int workers, long duration, IntFunction<Reply> request)
            throws Exception {
        var ready = new CountDownLatch(workers);
        var start = new CountDownLatch(1);
        var timing = new long[1];
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<java.util.concurrent.Future<List<Reply>>>();
            long[] starts = new long[workers];
            for (int worker = 0; worker < workers; worker++) {
                int index = worker;
                tasks.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    starts[index] = System.nanoTime();
                    var samples = new ArrayList<Reply>();
                    boolean measured = name != null;
                    do {
                        long before = System.nanoTime();
                        Reply reply = request.apply(index);
                        if (measured) samples.add(new Reply(reply.code, duration == 0 ? reply.body : "", System.nanoTime() - before));
                    } while (System.nanoTime() - timing[0] < duration);
                    return samples;
                }));
            }
            ready.await();
            timing[0] = System.nanoTime();
            start.countDown();
            var samples = new ArrayList<Reply>();
            for (var task : tasks) samples.addAll(task.get());
            long skew = java.util.Arrays.stream(starts).max().orElseThrow() -
                    java.util.Arrays.stream(starts).min().orElseThrow();
            var result = new BenchReport.Stage(name, workers, System.nanoTime() - timing[0], samples, skew);
            if (name != null) {
                String row = result.row();
                stages.add(row);
                System.out.println(row);
            }
            return result;
        }
    }

    private Reply send(String path, long user, UUID request, String body) {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(8))
                .header("X-User-Id", Long.toString(user));
        if (request != null) builder.header("X-Request-Id", request.toString());
        if (body != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        try {
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body(), 0);
        } catch (IOException failure) {
            return new Reply(0, failure.getClass().getSimpleName(), 0);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }

    private static long number(String json, String field) {
        var matcher = Pattern.compile("\"" + field + "\"\\s*:\\s*\"?(\\d+)").matcher(json);
        require(matcher.find(), "missing JSON field " + field);
        return Long.parseLong(matcher.group(1));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    record Reply(int code, String body, long nanos) {}
}
