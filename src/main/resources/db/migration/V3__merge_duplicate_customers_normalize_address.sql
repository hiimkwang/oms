-- V3: Dọn dữ liệu khách hàng & địa chỉ (đối soát trên oms_backup_051026.sql lấy từ PRO ngày 05/10/2026)
--   1) Chuẩn hoá SĐT / tài khoản sàn: bỏ khoảng trắng 2 đầu (20 bản ghi dạng " demon00286"), '' -> NULL
--   2) Gộp khách TRÙNG SĐT: giữ khách id nhỏ nhất (khách gốc), dồn đơn hàng / phiếu thu-chi / báo giá
--      về khách gốc, bổ sung trường còn trống, xoá bản trùng. (PRO 05/10: 4 cặp trùng -> gộp 4 khách)
--   3) Địa chỉ dán từ PDF bị xuống dòng: thay xuống dòng bằng khoảng trắng, gộp khoảng trắng thừa,
--      bỏ khoảng trắng trước dấu phẩy, gộp ", ," thành ",", trim 2 đầu. (PRO 05/10: 6 đơn + 9 khách)
--   4) Bảng tool_configs cho cấu hình phí Shopee (Hibernate ddl-auto=update cũng tự tạo; để sẵn nếu chạy tay)
-- CHẠY TRÊN PRO: mysqldump trước, rồi chạy nguyên file: mysql -u<user> -p oms < V3__...sql
-- Yêu cầu MySQL 8.0+ (REGEXP_REPLACE). Idempotent: chạy lại không đổi gì.
-- Lưu ý: CREATE TABLE (DDL) trong MySQL tự COMMIT, nên các bảng backup / tool_configs được tạo
-- NGOÀI transaction; phần sửa dữ liệu (bước 1-3) nằm trọn trong 1 transaction.

SET NAMES utf8mb4;

-- ── 0) Bản sao để lùi lại nếu cần (tạo trước, ngoài transaction) ─────────────────
CREATE TABLE IF NOT EXISTS _bak_customers_20261005 AS SELECT * FROM customers;
CREATE TABLE IF NOT EXISTS _bak_orders_addr_20261005 AS
    SELECT id, order_code, customer_id, shipping_address, invoice_company_address FROM orders;

START TRANSACTION;

-- ── 1) SĐT: trim, rỗng -> NULL ──────────────────────────────────────────────────
UPDATE customers
SET phone = NULLIF(TRIM(phone), '')
WHERE phone IS NOT NULL AND (phone <> TRIM(phone) OR TRIM(phone) = '');

-- ── 2) Gộp khách trùng SĐT (so khớp bỏ hoa-thường) ──────────────────────────────
DROP TEMPORARY TABLE IF EXISTS tmp_cust_merge;
CREATE TEMPORARY TABLE tmp_cust_merge AS
SELECT c.id AS dup_id, k.keep_id
FROM customers c
JOIN (
    SELECT LOWER(TRIM(phone)) AS pk, MIN(id) AS keep_id
    FROM customers
    WHERE phone IS NOT NULL AND TRIM(phone) <> ''
    GROUP BY LOWER(TRIM(phone))
    HAVING COUNT(*) > 1
) k ON LOWER(TRIM(c.phone)) = k.pk AND c.id <> k.keep_id;

-- xem trước các khách sẽ bị gộp
SELECT m.dup_id, m.keep_id, d.code AS dup_code, d.full_name AS dup_name, d.phone,
       (SELECT COUNT(*) FROM orders o WHERE o.customer_id = m.dup_id) AS dup_orders
FROM tmp_cust_merge m JOIN customers d ON d.id = m.dup_id;

UPDATE orders o JOIN tmp_cust_merge m ON o.customer_id = m.dup_id
SET o.customer_id = m.keep_id;

UPDATE quotations q JOIN tmp_cust_merge m ON q.customer_id = m.dup_id
SET q.customer_id = m.keep_id;

UPDATE cash_transactions t JOIN tmp_cust_merge m ON t.target_id = m.dup_id AND t.target_group = 'CUSTOMER'
SET t.target_id = m.keep_id;

-- bổ sung trường còn trống cho khách gốc từ bản trùng (không ghi đè dữ liệu đã có)
UPDATE customers k
JOIN tmp_cust_merge m ON k.id = m.keep_id
JOIN customers d ON d.id = m.dup_id
SET k.full_name           = COALESCE(NULLIF(k.full_name, ''), d.full_name),
    k.ship_address_detail = COALESCE(NULLIF(k.ship_address_detail, ''), d.ship_address_detail),
    k.email               = COALESCE(NULLIF(k.email, ''), d.email),
    k.note                = COALESCE(NULLIF(k.note, ''), d.note);

DELETE c FROM customers c JOIN tmp_cust_merge m ON c.id = m.dup_id;
DROP TEMPORARY TABLE IF EXISTS tmp_cust_merge;

-- ── 3) Địa chỉ: xuống dòng -> khoảng trắng, dọn khoảng trắng / dấu phẩy thừa ────
UPDATE customers
SET ship_address_detail = NULLIF(TRIM(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(
        REPLACE(REPLACE(REPLACE(REPLACE(ship_address_detail, '\r\n', ' '), '\r', ' '), '\n', ' '), '\t', ' '),
        '[[:space:]]{2,}', ' '), '[[:space:]]+,', ','), ',([[:space:]]*,)+', ','), ',[[:space:]]*', ', ')), '')
WHERE ship_address_detail IS NOT NULL;

UPDATE customers
SET company_address = NULLIF(TRIM(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(
        REPLACE(REPLACE(REPLACE(REPLACE(company_address, '\r\n', ' '), '\r', ' '), '\n', ' '), '\t', ' '),
        '[[:space:]]{2,}', ' '), '[[:space:]]+,', ','), ',([[:space:]]*,)+', ','), ',[[:space:]]*', ', ')), '')
WHERE company_address IS NOT NULL;

UPDATE orders
SET shipping_address = NULLIF(TRIM(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(
        REPLACE(REPLACE(REPLACE(REPLACE(shipping_address, '\r\n', ' '), '\r', ' '), '\n', ' '), '\t', ' '),
        '[[:space:]]{2,}', ' '), '[[:space:]]+,', ','), ',([[:space:]]*,)+', ','), ',[[:space:]]*', ', ')), '')
WHERE shipping_address IS NOT NULL;

UPDATE orders
SET invoice_company_address = NULLIF(TRIM(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(REGEXP_REPLACE(
        REPLACE(REPLACE(REPLACE(REPLACE(invoice_company_address, '\r\n', ' '), '\r', ' '), '\n', ' '), '\t', ' '),
        '[[:space:]]{2,}', ' '), '[[:space:]]+,', ','), ',([[:space:]]*,)+', ','), ',[[:space:]]*', ', ')), '')
WHERE invoice_company_address IS NOT NULL;

COMMIT;

-- ── 4) Bảng cấu hình công cụ (phí Shopee ở trang Phân tích giá & Lãi sàn) ───────
--     App (ddl-auto=update) cũng tự tạo bảng này khi khởi động; để sẵn cho trường hợp chạy tay.
CREATE TABLE IF NOT EXISTS tool_configs (
    config_key   VARCHAR(100) NOT NULL,
    config_value LONGTEXT NULL,
    updated_by   VARCHAR(255) NULL,
    updated_at   DATETIME(6) NULL,
    PRIMARY KEY (config_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- ── Kiểm tra sau khi chạy (mong đợi 0 / 0 / 0 / 0) ──────────────────────────────
SELECT (SELECT COUNT(*) FROM (SELECT 1 FROM customers WHERE phone IS NOT NULL GROUP BY LOWER(TRIM(phone)) HAVING COUNT(*) > 1) t) AS dup_phone_groups,
       (SELECT COUNT(*) FROM customers WHERE phone <> TRIM(phone) OR phone = '')                                            AS phone_untrimmed,
       (SELECT COUNT(*) FROM customers WHERE ship_address_detail LIKE '%\n%' OR ship_address_detail LIKE '%\r%')           AS cust_addr_newline,
       (SELECT COUNT(*) FROM orders    WHERE shipping_address    LIKE '%\n%' OR shipping_address    LIKE '%\r%')           AS order_addr_newline;
