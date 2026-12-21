WITH bench_scope AS (
  SELECT * FROM auction WHERE title LIKE CONCAT('BENCH:',@run_id,':%')
)
SELECT 'seed_count', IF(COUNT(*)=@expected,0,1) FROM bench_scope
UNION ALL
SELECT 'leader_mismatch', COUNT(*) FROM bench_scope a
LEFT JOIN bid_record b ON b.auction_id=a.auction_id
 AND b.version=(SELECT MAX(r.version) FROM bid_record r WHERE r.auction_id=a.auction_id)
WHERE (b.bid_id IS NULL AND (a.leader_user_id IS NOT NULL OR a.current_price_cents<>a.starting_price_cents))
   OR (b.bid_id IS NOT NULL AND (NOT (a.leader_user_id <=> b.user_id) OR a.current_price_cents<>b.amount_cents))
UNION ALL
SELECT 'bid_sequence_and_cutoff', COUNT(*) FROM (
  SELECT b.*, a.min_increment_cents, a.start_at, a.end_at,
      COALESCE(LAG(b.amount_cents) OVER (PARTITION BY b.auction_id ORDER BY b.version),a.starting_price_cents) AS previous_price,
      ROW_NUMBER() OVER (PARTITION BY b.auction_id ORDER BY b.version) AS position
  FROM bench_scope a JOIN bid_record b USING (auction_id)
) bids WHERE amount_cents-previous_price<min_increment_cents OR version<>position OR created_at<start_at OR created_at>=end_at
UNION ALL
SELECT 'bid_request_record_outbox', COUNT(*) FROM bench_scope a
WHERE (SELECT COUNT(*) FROM bid_record b WHERE b.auction_id=a.auction_id)
   <> (SELECT COUNT(*) FROM outbox_event e WHERE e.aggregate_id=a.auction_id AND e.event_type='BID_ACCEPTED')
   OR EXISTS (
      SELECT 1 FROM bid_record b LEFT JOIN bid_request r
        ON r.user_id=b.user_id AND r.request_id=b.request_id
      WHERE b.auction_id=a.auction_id AND
        (r.request_row_id IS NULL OR r.auction_id<>b.auction_id OR r.state<>'SUCCEEDED'
         OR NOT (r.result_version <=> b.version) OR NOT (r.result_amount_cents <=> b.amount_cents)
         OR (SELECT COUNT(*) FROM outbox_event e WHERE e.aggregate_id=b.auction_id
             AND e.event_type='BID_ACCEPTED' AND e.payload->>'$.version'=CAST(b.version AS CHAR))<>1)
   )
   OR EXISTS (
      SELECT 1 FROM bid_request r LEFT JOIN bid_record b
        ON r.user_id=b.user_id AND r.request_id=b.request_id AND r.auction_id=b.auction_id
      WHERE r.auction_id=a.auction_id AND b.bid_id IS NULL
   )
UNION ALL
SELECT 'hotspot_replay_count', COUNT(*) FROM bench_scope a
WHERE (@scenario='s1-spike' AND (
    a.version<>1 OR a.status<>'LIVE' OR a.current_price_cents<>a.starting_price_cents+a.min_increment_cents
    OR (SELECT COUNT(*) FROM bid_record b WHERE b.auction_id=a.auction_id)<>1))
   OR (a.title LIKE '%:hotspot' AND (SELECT COUNT(*) FROM bid_record b WHERE b.auction_id=a.auction_id)<>5)
   OR (a.title LIKE '%:replay' AND (SELECT COUNT(*) FROM bid_record b WHERE b.auction_id=a.auction_id)<>1)
UNION ALL
SELECT 'expiry_state_order_event', COUNT(*) FROM bench_scope a
LEFT JOIN trade_order t USING (auction_id)
WHERE (@scenario IN ('s4','s5') OR (@scenario='s6-seed' AND a.title LIKE '%:recovery')) AND (
   (a.leader_user_id IS NULL AND (a.status<>'ENDED_UNSOLD' OR t.trade_id IS NOT NULL))
   OR (a.leader_user_id IS NOT NULL AND
       (a.status NOT IN ('ENDED_AWAITING_PAYMENT','COMPLETED','PAYMENT_EXPIRED') OR t.trade_id IS NULL
        OR t.buyer_id<>a.leader_user_id OR t.seller_id<>a.seller_id OR t.amount_cents<>a.current_price_cents))
   OR (SELECT COUNT(*) FROM auction_status_log l WHERE l.auction_id=a.auction_id AND l.reason='EXPIRY_WORKER')<>1
   OR (SELECT COUNT(*) FROM outbox_event e WHERE e.aggregate_id=a.auction_id AND e.event_type='AUCTION_ENDED')<>1
)
UNION ALL
SELECT 'funds_ledger_and_state', COUNT(*) FROM bench_scope a JOIN trade_order t USING (auction_id)
WHERE @scenario='s4' AND (
  (t.status='COMPLETED' AND (a.status<>'COMPLETED' OR NOT t.buyer_confirmed OR NOT t.seller_confirmed))
  OR (t.status='PAYMENT_EXPIRED' AND a.status<>'PAYMENT_EXPIRED')
  OR (t.status='PAID_AWAITING_HANDOFF' AND a.status<>'ENDED_AWAITING_PAYMENT')
  OR (a.title NOT LIKE '%:fund-race%' AND a.title NOT LIKE '%:fund-short-%' AND t.status<>'COMPLETED')
  OR (a.title LIKE '%:fund-race%' AND t.status NOT IN ('COMPLETED','PAYMENT_EXPIRED'))
  OR (a.title LIKE '%:fund-race%' AND EXISTS (
    SELECT 1 FROM wallet_ledger l WHERE l.trade_id=t.trade_id AND l.entry_type='PAY_FREEZE'
      AND l.created_at>=t.payment_deadline))
  OR (a.title LIKE '%:fund-short-%' AND t.status NOT IN ('COMPLETED','PAYMENT_EXPIRED'))
  OR (SELECT COUNT(*) FROM wallet_ledger l WHERE l.trade_id=t.trade_id)
      <> CASE t.status WHEN 'COMPLETED' THEN 3 WHEN 'PAID_AWAITING_HANDOFF' THEN 1 ELSE 0 END
  OR (t.status IN ('COMPLETED','PAID_AWAITING_HANDOFF') AND NOT EXISTS (
    SELECT 1 FROM wallet_ledger l WHERE l.trade_id=t.trade_id AND l.biz_no=CONCAT('TRADE:',t.trade_id,':PAY')
      AND l.line_no=1 AND l.user_id=t.buyer_id AND l.entry_type='PAY_FREEZE'
      AND l.available_delta_cents=-t.amount_cents AND l.frozen_delta_cents=t.amount_cents))
  OR (t.status='COMPLETED' AND 2<>(
    SELECT COUNT(*) FROM wallet_ledger l WHERE l.trade_id=t.trade_id AND l.biz_no=CONCAT('TRADE:',t.trade_id,':SETTLE')
      AND l.entry_type='TRADE_SETTLE' AND (
        (l.line_no=1 AND l.user_id=t.buyer_id AND l.available_delta_cents=0 AND l.frozen_delta_cents=-t.amount_cents)
        OR (l.line_no=2 AND l.user_id=t.seller_id AND l.available_delta_cents=t.amount_cents AND l.frozen_delta_cents=0))))
)
UNION ALL
SELECT 'wallet_reconciliation', COUNT(*) FROM wallet_account w
LEFT JOIN (
  SELECT user_id,SUM(available_delta_cents) available,SUM(frozen_delta_cents) frozen
  FROM wallet_ledger GROUP BY user_id
) l USING (user_id)
WHERE @scenario='s4' AND w.user_id IN (
   SELECT t.buyer_id FROM bench_scope a JOIN trade_order t USING(auction_id)
   UNION SELECT t.seller_id FROM bench_scope a JOIN trade_order t USING(auction_id)
) AND (w.available_cents<0 OR w.frozen_cents<0
  OR NOT (w.available_cents <=> l.available) OR NOT (w.frozen_cents <=> l.frozen));
