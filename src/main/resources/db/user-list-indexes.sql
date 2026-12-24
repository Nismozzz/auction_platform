SET @user_list_index_sql = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='trade_order' AND index_name='idx_trade_buyer_id'),
  'SELECT 1',
  'ALTER TABLE trade_order ADD INDEX idx_trade_buyer_id (buyer_id,trade_id)'
);
PREPARE user_list_index FROM @user_list_index_sql;
EXECUTE user_list_index;
DEALLOCATE PREPARE user_list_index;

SET @user_list_index_sql = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='trade_order' AND index_name='idx_trade_seller_id'),
  'SELECT 1',
  'ALTER TABLE trade_order ADD INDEX idx_trade_seller_id (seller_id,trade_id)'
);
PREPARE user_list_index FROM @user_list_index_sql;
EXECUTE user_list_index;
DEALLOCATE PREPARE user_list_index;

SET @user_list_index_sql = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='auction' AND index_name='idx_auction_campus_seller_end'),
  'SELECT 1',
  'ALTER TABLE auction ADD INDEX idx_auction_campus_seller_end (campus_id,seller_id,end_at,auction_id)'
);
PREPARE user_list_index FROM @user_list_index_sql;
EXECUTE user_list_index;
DEALLOCATE PREPARE user_list_index;

SET @user_list_index_sql = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='auction' AND index_name='idx_auction_campus_leader_end'),
  'SELECT 1',
  'ALTER TABLE auction ADD INDEX idx_auction_campus_leader_end (campus_id,leader_user_id,end_at,auction_id)'
);
PREPARE user_list_index FROM @user_list_index_sql;
EXECUTE user_list_index;
DEALLOCATE PREPARE user_list_index;
