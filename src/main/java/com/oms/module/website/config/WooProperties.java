package com.oms.module.website.config;

import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Cấu hình đồng bộ với website WooCommerce (mechkey.vn).
 * Khoá API KHÔNG ghi vào file cấu hình trong git: đặt qua biến môi trường trên máy chủ
 * (WOO_CONSUMER_KEY, WOO_CONSUMER_SECRET, WOO_WEBHOOK_SECRET). Xem docs/DONG_BO_WEBSITE.md.
 */
@Component
@Getter
public class WooProperties {

    /** Bật/tắt toàn bộ đồng bộ. Tắt thì lịch tự động và webhook đều bỏ qua. */
    @Value("${app.woo.enabled:${WOO_SYNC_ENABLED:false}}")
    private boolean enabled;

    @Value("${app.woo.base-url:https://mechkey.vn}")
    private String baseUrl;

    @Value("${app.woo.consumer-key:${WOO_CONSUMER_KEY:}}")
    private String consumerKey;

    @Value("${app.woo.consumer-secret:${WOO_CONSUMER_SECRET:}}")
    private String consumerSecret;

    /** Khoá bí mật của webhook (điền giống hệt ô "Secret" khi tạo webhook trong WooCommerce). */
    @Value("${app.woo.webhook-secret:${WOO_WEBHOOK_SECRET:}}")
    private String webhookSecret;

    /** Mã kênh bán gắn cho đơn từ website (phải có trong Cài đặt > Kênh bán hàng; chưa có thì tự tạo). */
    @Value("${app.woo.channel-code:WEBSITE}")
    private String channelCode;

    /** Chi nhánh xuất hàng cho đơn web. Để trống = chi nhánh đầu tiên (chi nhánh chính). */
    @Value("${app.woo.branch-id:}")
    private String branchId;

    /**
     * Đẩy giá bán OMS lên web (giá khách trả). Tắt mặc định: bật sau khi đã soát giá trong OMS
     * (xem trước ở trang Đồng bộ website), vì giá OMS cũ khai dở sẽ ghi đè giá web.
     */
    @Value("${app.woo.price-sync:${WOO_PRICE_SYNC:false}}")
    private boolean priceSync;

    public boolean hasApiKey() {
        return consumerKey != null && !consumerKey.isBlank()
                && consumerSecret != null && !consumerSecret.isBlank();
    }

    public boolean isReady() {
        return enabled && hasApiKey();
    }

    public Long branchIdOrNull() {
        if (branchId == null || branchId.isBlank()) return null;
        try {
            return Long.valueOf(branchId.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
