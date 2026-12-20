CREATE TABLE IF NOT EXISTS auction (
  auction_id BIGINT NOT NULL AUTO_INCREMENT,
  campus_id BIGINT NOT NULL,
  seller_id BIGINT NOT NULL,
  title VARCHAR(160) NOT NULL,
  description VARCHAR(2000) NOT NULL,
  starting_price_cents BIGINT NOT NULL,
  current_price_cents BIGINT NOT NULL,
  min_increment_cents BIGINT NOT NULL,
  leader_user_id BIGINT NULL,
  start_at TIMESTAMP(3) NOT NULL,
  end_at TIMESTAMP(3) NOT NULL,
  status VARCHAR(32) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (auction_id),
  KEY idx_auction_browse (campus_id,status,end_at,auction_id),
  KEY idx_auction_expiry (status,end_at,auction_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS bid_request (
  request_row_id BIGINT NOT NULL AUTO_INCREMENT,
  user_id BIGINT NOT NULL,
  request_id CHAR(36) NOT NULL,
  auction_id BIGINT NOT NULL,
  request_digest VARCHAR(160) NOT NULL,
  state VARCHAR(24) NOT NULL,
  result_version BIGINT NULL,
  result_amount_cents BIGINT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  completed_at TIMESTAMP(3) NULL,
  PRIMARY KEY (request_row_id),
  UNIQUE KEY uk_bid_request_user_request (user_id,request_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS bid_record (
  bid_id BIGINT NOT NULL AUTO_INCREMENT,
  auction_id BIGINT NOT NULL,
  campus_id BIGINT NOT NULL,
  user_id BIGINT NOT NULL,
  request_id CHAR(36) NOT NULL,
  amount_cents BIGINT NOT NULL,
  version BIGINT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (bid_id),
  UNIQUE KEY uk_bid_request (user_id,request_id),
  UNIQUE KEY uk_bid_version (auction_id,version),
  KEY idx_bid_history (auction_id,created_at,bid_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS outbox_event (
  event_id BIGINT NOT NULL AUTO_INCREMENT,
  aggregate_id BIGINT NOT NULL,
  event_type VARCHAR(48) NOT NULL,
  payload JSON NOT NULL,
  available_at TIMESTAMP(3) NOT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
  retry_count INT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (event_id),
  KEY idx_outbox_due (status,available_at,event_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS auction_status_log (
  log_id BIGINT NOT NULL AUTO_INCREMENT,
  auction_id BIGINT NOT NULL,
  from_status VARCHAR(32) NULL,
  to_status VARCHAR(32) NOT NULL,
  reason VARCHAR(64) NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (log_id),
  KEY idx_status_log_auction (auction_id,log_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS wallet_account (
  user_id BIGINT NOT NULL,
  available_cents BIGINT NOT NULL DEFAULT 0,
  frozen_cents BIGINT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 0,
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (user_id),
  CHECK (available_cents >= 0),
  CHECK (frozen_cents >= 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS trade_order (
  trade_id BIGINT NOT NULL AUTO_INCREMENT,
  auction_id BIGINT NOT NULL,
  campus_id BIGINT NOT NULL,
  buyer_id BIGINT NOT NULL,
  seller_id BIGINT NOT NULL,
  amount_cents BIGINT NOT NULL,
  status VARCHAR(32) NOT NULL,
  payment_deadline TIMESTAMP(3) NOT NULL,
  buyer_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
  seller_confirmed BOOLEAN NOT NULL DEFAULT FALSE,
  version BIGINT NOT NULL DEFAULT 0,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (trade_id),
  UNIQUE KEY uk_trade_auction (auction_id),
  KEY idx_trade_payment_deadline (status,payment_deadline)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS wallet_ledger (
  entry_id BIGINT NOT NULL AUTO_INCREMENT,
  biz_no VARCHAR(96) NOT NULL,
  line_no TINYINT NOT NULL,
  user_id BIGINT NOT NULL,
  available_delta_cents BIGINT NOT NULL,
  frozen_delta_cents BIGINT NOT NULL,
  entry_type VARCHAR(32) NOT NULL,
  trade_id BIGINT NOT NULL,
  created_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (entry_id),
  UNIQUE KEY uk_ledger_biz_line (biz_no,line_no),
  KEY idx_ledger_user_time (user_id,created_at,entry_id)
) ENGINE=InnoDB;

INSERT IGNORE INTO wallet_account(user_id,available_cents,frozen_cents) VALUES
  (1001,100000,0),(1002,100000,0),(2001,100000,0),(2002,100000,0);
INSERT IGNORE INTO wallet_ledger(biz_no,line_no,user_id,available_delta_cents,frozen_delta_cents,entry_type,trade_id)
  SELECT CONCAT('WALLET:OPEN:',user_id),1,user_id,available_cents,frozen_cents,'OPENING_BALANCE',0 FROM wallet_account;
