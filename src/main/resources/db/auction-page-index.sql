SET @auction_page_index_sql = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='auction' AND index_name='idx_auction_campus_end'),
  'SELECT 1',
  'ALTER TABLE auction ADD INDEX idx_auction_campus_end (campus_id,end_at,auction_id)'
);
PREPARE auction_page_index FROM @auction_page_index_sql;
EXECUTE auction_page_index;
DEALLOCATE PREPARE auction_page_index;
