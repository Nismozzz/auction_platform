package cn.campus.auction;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "auction.rocketmq.enabled", havingValue = "true")
class AuctionExpiryRocketMq {
    private static final Logger log = LoggerFactory.getLogger(AuctionExpiryRocketMq.class);
    static final String TOPIC = "auction-expiry";
    private static final String GROUP = "auction-expiry-workers";
    private static final long MIN_DELIVERY_DELAY_MS = 1000;

    private final JdbcTemplate jdbc;
    private final AuctionExpiryWorker expiry;
    private final MeterRegistry metrics;
    private final ClientServiceProvider provider = ClientServiceProvider.loadService();
    private final ClientConfiguration configuration;
    private final long pollIntervalMs;
    private final ScheduledExecutorService dispatcher = Executors.newSingleThreadScheduledExecutor(
            task -> new Thread(task, "auction-outbox-dispatcher"));

    private Producer producer;
    private PushConsumer consumer;

    AuctionExpiryRocketMq(JdbcTemplate jdbc, AuctionExpiryWorker expiry, MeterRegistry metrics,
                          @Value("${auction.rocketmq.endpoints}") String endpoints,
                          @Value("${auction.rocketmq.ssl}") boolean ssl,
                          @Value("${auction.rocketmq.poll-interval-ms}") long pollIntervalMs) {
        this.jdbc = jdbc;
        this.expiry = expiry;
        this.metrics = metrics;
        this.pollIntervalMs = pollIntervalMs;
        this.configuration = ClientConfiguration.newBuilder()
                .setEndpoints(endpoints)
                .enableSsl(ssl)
                .setRequestTimeout(Duration.ofSeconds(3))
                .setMaxStartupAttempts(1)
                .build();
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        dispatcher.scheduleWithFixedDelay(this::poll, 0, pollIntervalMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void poll() {
        if (dispatcher.isShutdown()) return;
        try {
            if (consumer == null) {
                consumer = provider.newPushConsumerBuilder()
                        .setClientConfiguration(configuration)
                        .setConsumerGroup(GROUP)
                        .setSubscriptionExpressions(Map.of(TOPIC, FilterExpression.SUB_ALL))
                        .setConsumptionThreadCount(4)
                        .setMessageListener(this::consume)
                        .build();
            }
            if (producer == null) {
                producer = provider.newProducerBuilder()
                        .setClientConfiguration(configuration)
                        .setTopics(TOPIC)
                        .setMaxAttempts(1)
                        .build();
            }
            dispatch(producer);
        } catch (Exception exception) {
            metrics.counter("auction.rocketmq.dispatch.failure").increment();
            log.warn("auction expiry outbox dispatch failed", exception);
        }
    }

    void dispatch(Producer sender) throws ClientException {
        List<OutboxRow> events = jdbc.query("""
                SELECT event_id,aggregate_id,available_at
                FROM outbox_event
                WHERE event_type='AUCTION_END' AND status='PENDING'
                  AND available_at<=CURRENT_TIMESTAMP(3)+INTERVAL 1 HOUR
                ORDER BY available_at,event_id LIMIT 50
                """, (rs, row) -> new OutboxRow(rs.getLong("event_id"), rs.getLong("aggregate_id"),
                rs.getTimestamp("available_at").getTime()));
        for (OutboxRow event : events) {
            if (dispatcher.isShutdown()) return;
            long deliveryAt = Math.max(event.endAtMillis(), System.currentTimeMillis() + MIN_DELIVERY_DELAY_MS);
            Message message = provider.newMessageBuilder()
                    .setTopic(TOPIC)
                    .setKeys(Long.toString(event.eventId()))
                    .setBody(Long.toString(event.auctionId()).getBytes(StandardCharsets.UTF_8))
                    .setDeliveryTimestamp(deliveryAt)
                    .build();
            try {
                sender.send(message);
            } catch (ClientException exception) {
                jdbc.update("UPDATE outbox_event SET retry_count=retry_count+1 WHERE event_id=? AND status='PENDING'",
                        event.eventId());
                throw exception;
            }
            if (jdbc.update("UPDATE outbox_event SET status='SENT' WHERE event_id=? AND status='PENDING'",
                    event.eventId()) == 1) {
                metrics.counter("auction.rocketmq.dispatched").increment();
            }
        }
    }

    ConsumeResult consume(MessageView message) {
        try {
            long auctionId = Long.parseLong(StandardCharsets.UTF_8.decode(message.getBody()).toString());
            if (auctionId <= 0) throw new IllegalArgumentException("invalid auction id");
            AuctionExpiryWorker.ExpiryResult result = expiry.expireAuction(auctionId);
            metrics.counter("auction.rocketmq.consumed", "result", result.name()).increment();
            return result == AuctionExpiryWorker.ExpiryResult.NOT_DUE ? ConsumeResult.FAILURE : ConsumeResult.SUCCESS;
        } catch (Exception exception) {
            metrics.counter("auction.rocketmq.consume.failure").increment();
            log.warn("auction expiry message failed messageId={}", message.getMessageId(), exception);
            return ConsumeResult.FAILURE;
        }
    }

    @PreDestroy
    void stop() {
        dispatcher.shutdownNow();
        synchronized (this) {
            close(producer);
            close(consumer);
        }
    }

    private void close(Closeable client) {
        if (client == null) return;
        try {
            client.close();
        } catch (IOException exception) {
            log.warn("failed to close RocketMQ client", exception);
        }
    }

    private record OutboxRow(long eventId, long auctionId, long endAtMillis) {}
}
