package com.oms.module.website.service;

import com.oms.module.website.config.WooProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Lịch đồng bộ website (chỉ chạy khi app.woo.enabled=true và đã có khoá API):
 * - mỗi 2 phút: nhận đơn web mới/đổi (dự phòng khi webhook trượt) rồi đẩy tồn kho + giá đã thay đổi lên web;
 * - 3h15 sáng: đẩy lại toàn bộ tồn kho + giá để chắc chắn web khớp OMS.
 * Giá: chỉ sản phẩm đã khai giá bán trong OMS (xem WebPriceSyncService).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WebSyncScheduler {

    private final WooProperties props;
    private final WebOrderSyncService orderSyncService;
    private final WebStockSyncService stockSyncService;
    private final WebPriceSyncService priceSyncService;
    private final WebProductMatchService matchService;
    private final WebSyncSupport support;
    private final com.oms.module.website.repository.WebProductLinkRepository linkRepository;

    static final String KEY_FIRST_MATCH_DONE = "WOO_FIRST_MATCH_DONE";

    @Scheduled(initialDelayString = "${app.woo.initial-delay-ms:60000}", fixedDelayString = "${app.woo.interval-ms:120000}")
    public void everyFewMinutes() {
        if (!props.isReady()) return;
        firstAutoMatch();
        try {
            orderSyncService.pullRecent();
        } catch (Exception e) {
            log.warn("Quét đơn website lỗi: {}", e.getMessage());
        }
        try {
            stockSyncService.pushChanged();
        } catch (Exception e) {
            log.warn("Đẩy tồn kho website lỗi: {}", e.getMessage());
        }
        try {
            priceSyncService.pushChanged();
        } catch (Exception e) {
            log.warn("Đẩy giá website lỗi: {}", e.getMessage());
        }
    }

    /**
     * Lần đầu bật đồng bộ mà chưa có cặp ghép nào -> tự chạy "Tự ghép" 1 lần (chỉ cặp chắc chắn: trùng SKU / tên khớp,
     * không màu/switch trái nhau). Cặp chưa chắc để chủ shop ghép tay. Chạy xong đánh dấu, không bao giờ tự chạy lại.
     */
    private void firstAutoMatch() {
        if (support.getSetting(KEY_FIRST_MATCH_DONE) != null) return;
        try {
            if (linkRepository.count() == 0) {
                WebProductMatchService.AutoResult r = matchService.autoMatch();
                log.info("Lần đầu bật đồng bộ: tự ghép {} cặp, {} cần chủ shop xem, {} lỗi", r.linked(), r.needReview(), r.errors().size());
            }
            support.putSetting(KEY_FIRST_MATCH_DONE, java.time.Instant.now().toString(), "Đã tự ghép sản phẩm lần đầu bật đồng bộ");
        } catch (Exception e) {
            log.warn("Tự ghép lần đầu lỗi (sẽ thử lại lần quét sau): {}", e.getMessage());
        }
    }

    @Scheduled(cron = "${app.woo.full-sync-cron:0 15 3 * * *}")
    public void nightly() {
        if (!props.isReady()) return;
        try {
            WebStockSyncService.PushResult r = stockSyncService.pushAll();
            log.info("Đối chiếu tồn kho website ban đêm: {} sản phẩm, {} cập nhật, {} lỗi", r.checked(), r.pushed(), r.errors().size());
        } catch (Exception e) {
            log.warn("Đối chiếu tồn kho website ban đêm lỗi: {}", e.getMessage());
        }
        try {
            WebPriceSyncService.PriceResult p = priceSyncService.pushAll();
            log.info("Đối chiếu giá website ban đêm: {} sản phẩm có giá OMS, {} đổi, {} lỗi", p.checked(), p.changed(), p.errors().size());
        } catch (Exception e) {
            log.warn("Đối chiếu giá website ban đêm lỗi: {}", e.getMessage());
        }
    }
}
