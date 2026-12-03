CREATE INDEX gift_history_by_sender ON gift_orders(user_id,created_at,id);
CREATE INDEX income_history_by_host ON anchor_income(host_id,created_at,order_id);
CREATE INDEX payment_order_lookup ON payment_notifications(order_id,result,outcome,provider_payment_id);
CREATE INDEX event_aggregate_lookup ON outbox_events(event_type,aggregate_id);
