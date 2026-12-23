SET @outbox_dispatch_index_sql = IF(
  EXISTS (SELECT 1 FROM information_schema.statistics
          WHERE table_schema=DATABASE() AND table_name='outbox_event' AND index_name='idx_outbox_event_dispatch'),
  'SELECT 1',
  'ALTER TABLE outbox_event ADD INDEX idx_outbox_event_dispatch (event_type,status,available_at,event_id)'
);
PREPARE outbox_dispatch_index FROM @outbox_dispatch_index_sql;
EXECUTE outbox_dispatch_index;
DEALLOCATE PREPARE outbox_dispatch_index;
