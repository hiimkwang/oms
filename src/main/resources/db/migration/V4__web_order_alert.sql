-- Cảnh báo từ website gắn lên đơn (web huỷ/hoàn tiền sau khi đóng gói, web sửa đơn sau đóng gói, đơn web cần kiểm tra...)
-- Máy chủ chạy ddl-auto=validate -> phải chạy tay script này TRƯỚC khi đưa bản jar mới lên.
ALTER TABLE orders
    ADD COLUMN web_alert        VARCHAR(100)  NULL,
    ADD COLUMN web_alert_detail VARCHAR(1000) NULL,
    ADD COLUMN web_alert_at     DATETIME(6)   NULL;
CREATE INDEX idx_orders_web_alert ON orders (web_alert);
