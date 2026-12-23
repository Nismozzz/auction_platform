package cn.campus.auction;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.message.Message;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.apis.producer.Producer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuctionExpiryRocketMqTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AuctionExpiryWorker worker = mock(AuctionExpiryWorker.class);
    private final Producer producer = mock(Producer.class);
    private final AuctionExpiryRocketMq rocketMq = new AuctionExpiryRocketMq(
            jdbc, worker, new SimpleMeterRegistry(), "localhost:8081", false, 1000);

    @AfterEach
    void stopDispatcher() {
        rocketMq.stop();
    }

    @Test
    void sendsScheduledExpiryBeforeMarkingOutboxSent() throws Exception {
        Instant deliveryTime = pendingAuctionEndsInFiveMinutes();

        rocketMq.dispatch(producer);

        var order = inOrder(producer, jdbc);
        var sent = org.mockito.ArgumentCaptor.forClass(Message.class);
        order.verify(producer).send(sent.capture());
        order.verify(jdbc).update(contains("status='SENT'"), eq(9L));
        assertEquals("auction-expiry", sent.getValue().getTopic());
        assertEquals(deliveryTime.toEpochMilli(), sent.getValue().getDeliveryTimestamp().orElseThrow());
        assertEquals("42", StandardCharsets.UTF_8.decode(sent.getValue().getBody()).toString());
    }

    @Test
    void keepsOutboxPendingWhenTheBrokerRejectsTheMessage() throws Exception {
        pendingAuctionEndsInFiveMinutes();
        when(producer.send(any())).thenThrow(mock(ClientException.class));

        assertThrows(ClientException.class, () -> rocketMq.dispatch(producer));

        verify(jdbc).update(contains("retry_count=retry_count+1"), eq(9L));
        verify(jdbc, never()).update(contains("status='SENT'"), eq(9L));
    }

    @Test
    void retriesEarlyMessagesAndAcknowledgesCompletedAndDuplicateExpiry() {
        when(worker.expireAuction(42L)).thenReturn(AuctionExpiryWorker.ExpiryResult.NOT_DUE,
                AuctionExpiryWorker.ExpiryResult.EXPIRED, AuctionExpiryWorker.ExpiryResult.ALREADY_HANDLED);

        assertEquals(ConsumeResult.FAILURE, rocketMq.consume(expiryMessage()));
        assertEquals(ConsumeResult.SUCCESS, rocketMq.consume(expiryMessage()));
        assertEquals(ConsumeResult.SUCCESS, rocketMq.consume(expiryMessage()));
    }

    private MessageView expiryMessage() {
        MessageView message = mock(MessageView.class);
        when(message.getBody()).thenReturn(ByteBuffer.wrap("42".getBytes(StandardCharsets.UTF_8)));
        return message;
    }

    private Instant pendingAuctionEndsInFiveMinutes() throws Exception {
        Instant delivery = Instant.ofEpochMilli(System.currentTimeMillis() + 300_000);
        ResultSet result = mock(ResultSet.class);
        when(result.getLong("event_id")).thenReturn(9L);
        when(result.getLong("aggregate_id")).thenReturn(42L);
        when(result.getTimestamp("available_at")).thenReturn(Timestamp.from(delivery));
        when(jdbc.query(contains("event_type='AUCTION_END'"), org.mockito.ArgumentMatchers.<RowMapper<Object>>any()))
                .thenAnswer(call -> List.of(call.<RowMapper<Object>>getArgument(1).mapRow(result, 0)));
        return delivery;
    }
}
