CREATE TABLE wallets (user_id VARCHAR(36) PRIMARY KEY, balance_coins BIGINT NOT NULL);
CREATE TABLE wallet_ledger (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, entry_type VARCHAR(30) NOT NULL, business_id VARCHAR(36) NOT NULL, delta_coins BIGINT NOT NULL, balance_coins BIGINT NOT NULL, created_at TIMESTAMP(6) NOT NULL, UNIQUE(user_id,entry_type,business_id));
CREATE TABLE gift_catalog (id VARCHAR(36) PRIMARY KEY, name VARCHAR(100) NOT NULL, icon_url VARCHAR(2048), unit_coins BIGINT NOT NULL, price_version VARCHAR(36) NOT NULL, available BOOLEAN NOT NULL);
INSERT INTO gift_catalog VALUES ('rose','玫瑰',NULL,80,'v1',TRUE);
CREATE TABLE gift_orders (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, idem_key VARCHAR(100) NOT NULL, room_id VARCHAR(36) NOT NULL, session_id VARCHAR(36) NOT NULL, gift_id VARCHAR(36) NOT NULL, quantity INT NOT NULL, price_version VARCHAR(36) NOT NULL, total_coins BIGINT NOT NULL, balance_coins BIGINT NOT NULL, created_at TIMESTAMP(6) NOT NULL, UNIQUE(user_id,idem_key));
CREATE TABLE recharge_orders (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, idem_key VARCHAR(100) NOT NULL, original_fen BIGINT NOT NULL, discount_fen BIGINT NOT NULL, payable_fen BIGINT NOT NULL, credited_coins BIGINT NOT NULL, coupon_id VARCHAR(36), status VARCHAR(30) NOT NULL, created_at TIMESTAMP(6) NOT NULL, pay_by TIMESTAMP(6) NOT NULL, UNIQUE(user_id,idem_key));
CREATE TABLE payment_notifications (notification_id VARCHAR(100) PRIMARY KEY, provider_payment_id VARCHAR(100) NOT NULL, order_id VARCHAR(36) NOT NULL, amount_fen BIGINT NOT NULL, currency VARCHAR(3) NOT NULL, result VARCHAR(20) NOT NULL, outcome VARCHAR(30) NOT NULL, created_at TIMESTAMP(6) NOT NULL);
CREATE TABLE payment_provider_ids (provider_payment_id VARCHAR(100) PRIMARY KEY, order_id VARCHAR(36) NOT NULL);
CREATE TABLE anchor_income (order_id VARCHAR(36) PRIMARY KEY, host_id VARCHAR(36) NOT NULL, room_id VARCHAR(36) NOT NULL, session_id VARCHAR(36) NOT NULL, amount_coins BIGINT NOT NULL, created_at TIMESTAMP(6) NOT NULL);

CREATE TABLE payment_rejections (id VARCHAR(36) PRIMARY KEY, reason VARCHAR(30) NOT NULL, created_at TIMESTAMP(6) NOT NULL);
