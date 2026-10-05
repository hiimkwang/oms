-- V2: Thêm index hiệu suất cho các cột hay dùng trong WHERE / GROUP BY / ORDER BY
-- Dùng DROP + ADD để script chạy được trên cả fresh DB lẫn DB đã tồn tại (baseline-on-migrate)

-- ── ORDERS ────────────────────────────────────────────────────────────────────
ALTER TABLE orders DROP INDEX IF EXISTS idx_orders_status;
ALTER TABLE orders ADD INDEX idx_orders_status (status);

ALTER TABLE orders DROP INDEX IF EXISTS idx_orders_created_at;
ALTER TABLE orders ADD INDEX idx_orders_created_at (created_at);

ALTER TABLE orders DROP INDEX IF EXISTS idx_orders_payment_status;
ALTER TABLE orders ADD INDEX idx_orders_payment_status (payment_status);

ALTER TABLE orders DROP INDEX IF EXISTS idx_orders_channel;
ALTER TABLE orders ADD INDEX idx_orders_channel (sales_channel_code);

-- ── RECEIPTS ──────────────────────────────────────────────────────────────────
ALTER TABLE receipts DROP INDEX IF EXISTS idx_receipts_status;
ALTER TABLE receipts ADD INDEX idx_receipts_status (status);

ALTER TABLE receipts DROP INDEX IF EXISTS idx_receipts_created_at;
ALTER TABLE receipts ADD INDEX idx_receipts_created_at (created_at);

ALTER TABLE receipts DROP INDEX IF EXISTS idx_receipts_payment_status;
ALTER TABLE receipts ADD INDEX idx_receipts_payment_status (payment_status);

-- ── CUSTOMERS ─────────────────────────────────────────────────────────────────
ALTER TABLE customers DROP INDEX IF EXISTS idx_customers_phone;
ALTER TABLE customers ADD INDEX idx_customers_phone (phone);

-- ── ORDER_DETAILS ─────────────────────────────────────────────────────────────
ALTER TABLE order_details DROP INDEX IF EXISTS idx_order_details_sku;
ALTER TABLE order_details ADD INDEX idx_order_details_sku (sku);

-- ── RETURN_ORDERS ─────────────────────────────────────────────────────────────
ALTER TABLE return_orders DROP INDEX IF EXISTS idx_return_orders_status;
ALTER TABLE return_orders ADD INDEX idx_return_orders_status (status);

ALTER TABLE return_orders DROP INDEX IF EXISTS idx_return_orders_created_at;
ALTER TABLE return_orders ADD INDEX idx_return_orders_created_at (created_at);

-- ── CASH_TRANSACTIONS ─────────────────────────────────────────────────────────
ALTER TABLE cash_transactions DROP INDEX IF EXISTS idx_cash_transactions_created_at;
ALTER TABLE cash_transactions ADD INDEX idx_cash_transactions_created_at (created_at);
