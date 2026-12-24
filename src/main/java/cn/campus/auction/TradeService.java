package cn.campus.auction;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.util.List;

@Service
public class TradeService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AuctionService auctions;

    public TradeService(JdbcTemplate jdbc, TransactionTemplate transactions, AuctionService auctions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.auctions = auctions;
    }

    public TradeView pay(long tradeId, long userId) {
        try {
            return transactions.execute(status -> {
                TradeView trade = lockedTrade(tradeId);
                requireBuyer(trade, userId);
                if (trade.status().equals("PAID_AWAITING_HANDOFF") || trade.status().equals("COMPLETED")) return trade;
                if (!trade.status().equals("AWAITING_PAYMENT")) conflict("trade is not awaiting payment");
                int changed = jdbc.update("UPDATE trade_order SET status='PAID_AWAITING_HANDOFF',version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE trade_id=? AND status='AWAITING_PAYMENT' AND payment_deadline>CURRENT_TIMESTAMP(3)", tradeId);
                if (changed != 1) conflict("trade payment deadline expired or status changed");
                Timestamp paidAt = jdbc.queryForObject("SELECT updated_at FROM trade_order WHERE trade_id=?", Timestamp.class, tradeId);
                int updated = jdbc.update("UPDATE wallet_account SET available_cents=available_cents-?,frozen_cents=frozen_cents+?,version=version+1 WHERE user_id=? AND available_cents>=?",
                        trade.amountCents(), trade.amountCents(), userId, trade.amountCents());
                if (updated != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "insufficient available balance");
                jdbc.update("INSERT INTO wallet_ledger(biz_no,line_no,user_id,available_delta_cents,frozen_delta_cents,entry_type,trade_id,created_at) VALUES(?,1,?,?,?,'PAY_FREEZE',?,?)",
                        "TRADE:" + tradeId + ":PAY", userId, -trade.amountCents(), trade.amountCents(), tradeId, paidAt);
                jdbc.update("INSERT INTO outbox_event(aggregate_id,event_type,payload,available_at,status) VALUES(?,'PAYMENT_COMPLETED',?,CURRENT_TIMESTAMP(3),'PENDING')",
                        trade.auctionId(), "{\"tradeId\":" + tradeId + "}");
                return lockedTrade(tradeId);
            });
        } catch (DuplicateKeyException duplicate) {
            return detail(tradeId);
        }
    }

    public TradeView confirmHandoff(long tradeId, long userId) {
        TradeView result = transactions.execute(status -> {
            TradeView trade = lockedTrade(tradeId);
            if (!trade.status().equals("PAID_AWAITING_HANDOFF")) conflict("trade is not awaiting handoff");
            boolean buyer = trade.buyerId() == userId;
            boolean seller = trade.sellerId() == userId;
            if (!buyer && !seller) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not a party to this trade");
            if (buyer && !trade.buyerConfirmed()) jdbc.update("UPDATE trade_order SET buyer_confirmed=TRUE,version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE trade_id=?", tradeId);
            if (seller && !trade.sellerConfirmed()) jdbc.update("UPDATE trade_order SET seller_confirmed=TRUE,version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE trade_id=?", tradeId);
            TradeView updated = lockedTrade(tradeId);
            if (updated.buyerConfirmed() && updated.sellerConfirmed()) {
                jdbc.update("UPDATE wallet_account SET frozen_cents=frozen_cents-?,version=version+1 WHERE user_id=? AND frozen_cents>=?",
                        updated.amountCents(), updated.buyerId(), updated.amountCents());
                jdbc.update("UPDATE wallet_account SET available_cents=available_cents+?,version=version+1 WHERE user_id=?",
                        updated.amountCents(), updated.sellerId());
                jdbc.update("INSERT INTO wallet_ledger(biz_no,line_no,user_id,available_delta_cents,frozen_delta_cents,entry_type,trade_id) VALUES(?,1,?,0,?,'TRADE_SETTLE',?),(?,2,?,?,0,'TRADE_SETTLE',?)",
                        "TRADE:" + tradeId + ":SETTLE", updated.buyerId(), -updated.amountCents(), tradeId,
                        "TRADE:" + tradeId + ":SETTLE", updated.sellerId(), updated.amountCents(), tradeId);
                jdbc.update("UPDATE trade_order SET status='COMPLETED',version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE trade_id=? AND status='PAID_AWAITING_HANDOFF'", tradeId);
                jdbc.update("UPDATE auction SET status='COMPLETED',version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE auction_id=? AND status='ENDED_AWAITING_PAYMENT'", updated.auctionId());
                jdbc.update("INSERT INTO outbox_event(aggregate_id,event_type,payload,available_at,status) VALUES(?,'TRADE_COMPLETED',?,CURRENT_TIMESTAMP(3),'PENDING')",
                        updated.auctionId(), "{\"tradeId\":" + tradeId + "}");
            }
            return detail(tradeId);
        });
        if (result.status().equals("COMPLETED")) auctions.refreshCache(result.auctionId());
        return result;
    }

    public TradeView detail(long tradeId) {
        TradeView result = jdbc.query("SELECT * FROM trade_order WHERE trade_id=?", rs -> rs.next() ? map(rs) : null, tradeId);
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "trade not found");
        return result;
    }

    public List<TradeView> myTrades(long userId) {
        return jdbc.query("""
                SELECT * FROM trade_order WHERE buyer_id=?
                UNION ALL
                SELECT * FROM trade_order WHERE seller_id=? AND buyer_id<>?
                ORDER BY trade_id DESC
                """, (rs, row) -> map(rs), userId, userId, userId);
    }

    public TradePage myTradesPage(long userId, int limit, Long before) {
        if (limit < 1 || limit > 100 || (before != null && before < 1)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid trade page size or cursor");
        }
        String cursorFilter = before == null ? "" : " AND trade_id<?";
        String sql = """
                SELECT * FROM (
                    (SELECT * FROM trade_order WHERE buyer_id=?%s ORDER BY trade_id DESC LIMIT ?)
                    UNION ALL
                    (SELECT * FROM trade_order WHERE seller_id=? AND buyer_id<>?%s ORDER BY trade_id DESC LIMIT ?)
                ) AS trade_page ORDER BY trade_id DESC LIMIT ?
                """.formatted(cursorFilter, cursorFilter);
        int fetch = limit + 1;
        Object[] args = before == null
                ? new Object[]{userId, fetch, userId, userId, fetch, fetch}
                : new Object[]{userId, before, fetch, userId, userId, before, fetch, fetch};
        List<TradeView> rows = jdbc.query(sql, (rs, row) -> map(rs), args);
        if (rows.size() <= limit) return new TradePage(rows, null);
        return new TradePage(rows.subList(0, limit), rows.get(limit - 1).tradeId());
    }

    public WalletView wallet(long userId) {
        WalletView result = jdbc.query("SELECT user_id,available_cents,frozen_cents,version FROM wallet_account WHERE user_id=?",
                rs -> rs.next() ? new WalletView(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)) : null, userId);
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "wallet not found");
        return result;
    }

    public void expirePayment(long tradeId) {
        Long expiredAuctionId = transactions.execute(status -> {
            TradeView trade = lockedTrade(tradeId);
            if (!trade.status().equals("AWAITING_PAYMENT")) return null;
            int changed = jdbc.update("UPDATE trade_order SET status='PAYMENT_EXPIRED',version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE trade_id=? AND status='AWAITING_PAYMENT' AND payment_deadline<=CURRENT_TIMESTAMP(3)", tradeId);
            if (changed == 1) {
                jdbc.update("UPDATE auction SET status='PAYMENT_EXPIRED',version=version+1,updated_at=CURRENT_TIMESTAMP(3) WHERE auction_id=? AND status='ENDED_AWAITING_PAYMENT'", trade.auctionId());
                jdbc.update("INSERT INTO outbox_event(aggregate_id,event_type,payload,available_at,status) VALUES(?,'PAYMENT_EXPIRED',?,CURRENT_TIMESTAMP(3),'PENDING')",
                        trade.auctionId(), "{\"tradeId\":" + tradeId + "}");
                return trade.auctionId();
            }
            return null;
        });
        if (expiredAuctionId != null) auctions.refreshCache(expiredAuctionId);
    }

    private TradeView lockedTrade(long tradeId) {
        TradeView trade = jdbc.query("SELECT * FROM trade_order WHERE trade_id=? FOR UPDATE", rs -> rs.next() ? map(rs) : null, tradeId);
        if (trade == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "trade not found");
        return trade;
    }

    private static TradeView map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TradeView(rs.getLong("trade_id"), rs.getLong("auction_id"), rs.getLong("buyer_id"), rs.getLong("seller_id"), rs.getLong("amount_cents"), rs.getString("status"), rs.getTimestamp("payment_deadline").toInstant(), rs.getBoolean("buyer_confirmed"), rs.getBoolean("seller_confirmed"), rs.getLong("version"));
    }

    private static void requireBuyer(TradeView trade, long userId) {
        if (trade.buyerId() != userId) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "only the winning bidder can pay");
    }

    private static void conflict(String message) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    public record TradeView(long tradeId, long auctionId, long buyerId, long sellerId, long amountCents,
                            String status, java.time.Instant paymentDeadline, boolean buyerConfirmed,
                            boolean sellerConfirmed, long version) {}
    public record TradePage(List<TradeView> items, Long nextCursor) {}
    public record WalletView(long userId, long availableCents, long frozenCents, long version) {}
}
