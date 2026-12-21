import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

final class BenchReport {
    private final String run;
    private final String base;
    private final String revision;
    String failure;

    BenchReport(String run, String base, String revision) {
        this.run = run;
        this.base = base;
        this.revision = revision;
    }

    void write(Path path, List<String> stages) throws IOException {
        var report = new StringBuilder("""
                # 竞拍压测报告

                - 运行编号 `%s`
                - 记录时间 `%s`
                - 目标 `%s`
                - 代码版本 `%s`
                - 客户端 `Java %s, %s/%s, %d logical CPUs`
                - HTTP 场景断言 %s

                | 场景 | 并发 | 样本 | 耗时秒 | 操作/秒 | 成功/秒 | P50 ms | P95 ms | P99 ms | 启动时差 ms | 结果计数 |
                |---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
                """.formatted(run, Instant.now(), base, revision, Runtime.version(), System.getProperty("os.name"),
                System.getProperty("os.arch"), Runtime.getRuntime().availableProcessors(),
                failure == null ? "通过" : "失败（" + failure + "）"));
        for (String stage : stages) report.append(stage).append('\n');
        report.append("\nS2 的操作是一次列表请求。写入阶梯和 S3 混合操作可包含多次 HTTP 请求。"
                + "HTTP 409 是业务冲突，0 表示客户端连接、读取或超时异常。数字仅代表本轮环境。\n");
        Files.writeString(path, report);
    }

    record Stage(String name, int concurrency, long nanos, List<AuctionBench.Reply> samples, long startSkewNanos) {
        long count(int code) {
            return samples.stream().filter(reply -> reply.code() == code).count();
        }

        double p99Millis() {
            return percentile(samples.stream().mapToLong(AuctionBench.Reply::nanos).sorted().toArray(), 0.99);
        }

        String row() {
            var statuses = new TreeMap<Integer, Integer>();
            for (var sample : samples) statuses.merge(sample.code(), 1, Integer::sum);
            long[] latency = samples.stream().mapToLong(AuctionBench.Reply::nanos).sorted().toArray();
            double seconds = nanos / 1e9;
            return String.format(Locale.ROOT, "| %s | %d | %d | %.3f | %.1f | %.1f | %.2f | %.2f | %.2f | %.2f | %s |",
                    name, concurrency, latency.length, seconds, latency.length / seconds, count(200) / seconds,
                    percentile(latency, 0.50), percentile(latency, 0.95), percentile(latency, 0.99), startSkewNanos / 1e6, statuses);
        }

        private static double percentile(long[] sorted, double quantile) {
            return sorted[(int) Math.ceil(sorted.length * quantile) - 1] / 1e6;
        }
    }
}
