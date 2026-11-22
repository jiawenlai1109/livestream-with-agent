CREATE TABLE coupon_batches (business_date DATE PRIMARY KEY, claimed INT NOT NULL);
CREATE TABLE coupons (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, coupon_type VARCHAR(20) NOT NULL, status VARCHAR(20) NOT NULL, business_date DATE NULL, reserved_order_id VARCHAR(36) NULL, created_at TIMESTAMP(6) NOT NULL, expires_at TIMESTAMP(6) NULL, UNIQUE(user_id,coupon_type,business_date));
CREATE TABLE welcome_coupon_grants (user_id VARCHAR(36) PRIMARY KEY, coupon_id VARCHAR(36) NOT NULL UNIQUE);
CREATE INDEX recharge_expiry_scan ON recharge_orders(status,pay_by,user_id);
CREATE INDEX recharge_user_expiry ON recharge_orders(user_id,status,pay_by);
