package cn.campus.auction;

import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/bid-requests")
public class BidRequestController {
    private final AuctionService auctions;
    public BidRequestController(AuctionService auctions) { this.auctions = auctions; }

    @GetMapping("/{requestId}")
    public AuctionService.BidResult result(@PathVariable UUID requestId, @RequestHeader("X-User-Id") long userId) {
        return auctions.requestResult(userId, requestId);
    }
}
