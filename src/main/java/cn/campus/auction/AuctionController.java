package cn.campus.auction;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/auctions")
public class AuctionController {
    private final AuctionService auctions;

    public AuctionController(AuctionService auctions) {
        this.auctions = auctions;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AuctionService.AuctionView publish(@RequestHeader("X-User-Id") long sellerId,
                                               @Valid @RequestBody PublishRequest request) {
        return auctions.publish(sellerId, request);
    }

    @GetMapping
    public List<AuctionService.AuctionView> list(@RequestParam(required = false) Long campusId,
                                                  @RequestParam(required = false) String status) {
        return auctions.list(campusId, status);
    }

    @GetMapping("/page")
    public AuctionService.AuctionPage page(@RequestParam(defaultValue = "1") long campusId,
                                           @RequestParam(required = false) String status,
                                           @RequestParam(required = false) String query,
                                           @RequestParam(defaultValue = "false") boolean mine,
                                           @RequestHeader(value = "X-User-Id", required = false) Long userId,
                                           @RequestParam(defaultValue = "24") int limit,
                                           @RequestParam(required = false) String cursor) {
        if (mine && (userId == null || userId < 1)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "missing user ID");
        }
        return auctions.page(campusId, status, query, mine ? userId : null, limit, cursor);
    }

    @GetMapping("/{auctionId}")
    public AuctionService.AuctionView detail(@PathVariable long auctionId) {
        return auctions.detail(auctionId);
    }

    @PostMapping("/{auctionId}/bids")
    public AuctionService.BidResult bid(@PathVariable long auctionId,
                                        @RequestHeader("X-User-Id") long userId,
                                        @RequestHeader("X-Request-Id") UUID requestId,
                                        @Valid @RequestBody BidRequest request) {
        return auctions.bid(auctionId, userId, requestId, request);
    }

    @GetMapping("/{auctionId}/bids")
    public List<AuctionService.BidView> bids(@PathVariable long auctionId) {
        return auctions.bids(auctionId);
    }

    public record PublishRequest(@NotNull Long campusId, @NotBlank String title,
                                 @NotBlank String description, @Min(1) long startingPriceCents,
                                 @Min(1) long minIncrementCents, @NotNull Instant startAt,
                                 @NotNull Instant endAt) {}
    public record BidRequest(@Min(1) long amountCents, @Min(0) long expectedVersion) {}
}
