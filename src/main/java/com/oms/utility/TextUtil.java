package com.oms.utility;

/**
 * Chuẩn hoá chuỗi nhập liệu dùng chung (địa chỉ, số điện thoại...).
 * Không phụ thuộc Spring để có thể dùng ở mọi tầng.
 */
public final class TextUtil {

    private TextUtil() {
    }

    /**
     * Địa chỉ dán từ PDF/Excel hay bị xuống dòng giữa chừng:
     * <pre>Xóm 34,\nNghi Kim,\nTP Vinh.</pre>
     * -> "Xóm 34, Nghi Kim, TP Vinh."
     * Quy tắc: mọi xuống dòng/tab -> 1 khoảng trắng; gộp khoảng trắng liên tiếp;
     * bỏ khoảng trắng trước dấu phẩy; gộp dấu phẩy rỗng ", ," -> ","; trim 2 đầu.
     * Trả về null nếu đầu vào null/rỗng.
     */
    public static String normalizeAddress(String s) {
        if (s == null) return null;
        String out = s.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        out = out.replaceAll("\\s{2,}", " ");
        out = out.replaceAll("\\s+,", ",");
        out = out.replaceAll(",(\\s*,)+", ",");
        out = out.replaceAll(",\\s*", ", ");
        out = out.trim();
        if (out.startsWith(",")) out = out.substring(1).trim();
        return out.isEmpty() ? null : out;
    }

    /**
     * SĐT / tài khoản sàn: bỏ khoảng trắng thừa 2 đầu (dữ liệu thực tế hay có " demon00286").
     * KHÔNG bỏ ký tự chữ vì trường này còn lưu username Shopee/TikTok.
     */
    public static String normalizePhone(String s) {
        if (s == null) return null;
        String out = s.trim().replaceAll("\\s{2,}", " ");
        return out.isEmpty() ? null : out;
    }

    /** Khoá so khớp SĐT: trim + lowercase (username sàn không phân biệt hoa thường). */
    public static String phoneKey(String s) {
        String p = normalizePhone(s);
        return p == null ? null : p.toLowerCase();
    }

    public static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
