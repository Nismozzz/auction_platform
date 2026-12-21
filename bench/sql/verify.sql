-- @run_id is supplied by run.sh; every check returns the number of violations.
WITH bench_auctions AS (
  SELECT * FROM auction WHERE campus_id=9999 AND title LIKE CONCAT('BENCH:', @run_id, ':%')
)

SELECT 'seed_count', IF(COUNT(*) >= 4, 0, 1) FROM bench_auctions
UNION ALL
SELECT 'leader_mismatch', COUNT(*) FROM bench_auctions a
LEFT JOIN bid_record b ON b.auction_id=a.auction_id
  AND b.version=(SELECT MAX(r.version) FROM bid_record r WHERE r.auction_id=a.auction_id)
WHERE (b.bid_id IS NULL AND (a.leader_user_id IS NOT NULL OR a.current_price_cents<>a.starting_price_cents))
   OR (b.bid_id IS NOT NULL AND (NOT (a.leader_user_id <=> b.user_id) OR a.current_price_cents<>b.amount_cents))
UNION ALL
SELECT 'invalid_bid', COUNT(*) FROM (
  SELECT b.*, a.min_increment_cents, a.start_at, a.end_at, a.seller_id,
    COALESCE(LAG(b.amount_cents) OVER (PARTITION BY b.auction_id ORDER BY b.version), a.starting_price_cents) AS prev_price
  FROM bid_record b JOIN bench_auctions a ON a.auction_id=b.auction_id
) r WHERE amount_cents-prev_price<min_increment_cents OR user_id=seller_id OR created_at<start_at OR created_at>=end_at
UNION ALL
SELECT 'request_record_mismatch', COUNT(*) FROM bid_request r
JOIN bench_auctions a ON a.auction_id=r.auction_id
LEFT JOIN bid_record b ON b.user_id=r.user_id AND b.request_id=r.request_id
WHERE r.state<>'SUCCEEDED' OR b.bid_id IS NULL OR r.result_version<>b.version OR r.result_amount_cents<>b.amount_cents
UNION ALL
SELECT 'record_without_request', COUNT(*) FROM bid_record b
JOIN bench_auctions a ON a.auction_id=b.auction_id
LEFT JOIN bid_request r ON r.user_id=b.user_id AND r.request_id=b.request_id
WHERE r.request_row_id IS NULL
UNION ALL
SELECT 'duplicate_request', COUNT(*) FROM (
 SELECT b.user_id,b.request_id FROM bid_record b JOIN bench_auctions a ON a.auction_id=b.auction_id GROUP BY b.user_id,b.request_id HAVING COUNT(*)>1
) r
UNION ALL
SELECT 'hotspot_replay_count', COUNT(*) FROM bench_auctions a
WHERE (a.title LIKE '%:hotspot' OR a.title LIKE '%:replay') AND (SELECT COUNT(*) FROM bid_record b WHERE b.auction_id=a.auction_id)<>1
UNION ALL
SELECT 'expiry_trade', COUNT(*) FROM bench_auctions a
WHERE a.title LIKE '%:expiry' AND (
 a.status<>'ENDED_AWAITING_PAYMENT' OR
 (SELECT COUNT(*) FROM trade_order t WHERE t.auction_id=a.auction_id AND t.buyer_id=a.leader_user_id AND t.amount_cents=a.current_price_cents)<>1
);
