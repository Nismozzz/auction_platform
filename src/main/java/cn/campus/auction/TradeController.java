package cn.campus.auction;

import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api")
public class TradeController {
    private final TradeService trades;
    public TradeController(TradeService trades) { this.trades = trades; }

    @PostMapping("/trades/{tradeId}/pay")
    public TradeService.TradeView pay(@PathVariable long tradeId, @RequestHeader("X-User-Id") long userId) {
        return trades.pay(tradeId, userId);
    }

    @PostMapping("/trades/{tradeId}/handoff/confirm")
    public TradeService.TradeView confirm(@PathVariable long tradeId, @RequestHeader("X-User-Id") long userId) {
        return trades.confirmHandoff(tradeId, userId);
    }

    @GetMapping("/me/trades")
    public List<TradeService.TradeView> myTrades(@RequestHeader("X-User-Id") long userId) {
        return trades.myTrades(userId);
    }

    @GetMapping("/me/wallet")
    public TradeService.WalletView wallet(@RequestHeader("X-User-Id") long userId) {
        return trades.wallet(userId);
    }
}
