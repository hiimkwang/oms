package com.oms.module.website.controller;

import com.oms.config.exception.BusinessException;
import com.oms.module.setting.repository.BranchRepository;
import com.oms.module.website.client.WooClient;
import com.oms.module.website.config.WooProperties;
import com.oms.module.website.entity.WebOrderSync;
import com.oms.module.website.repository.WebProductLinkRepository;
import com.oms.module.website.service.WebOrderSyncService;
import com.oms.module.website.service.WebPriceSyncService;
import com.oms.module.website.service.WebProductMatchService;
import com.oms.module.website.service.WebStockSyncService;
import com.oms.module.website.service.WebSyncSupport;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * Trang Cài đặt > Đồng bộ website (chỉ ADMIN: đường dẫn nằm dưới /api/v1/settings/**).
 * Không bao giờ trả khoá API / khoá webhook ra ngoài, chỉ báo "đã có / chưa có".
 */
@RestController
@RequestMapping("/api/v1/settings/web-sync")
@RequiredArgsConstructor
public class WebSyncApiController {

    private final WooProperties props;
    private final WooClient wooClient;
    private final WebSyncSupport support;
    private final WebOrderSyncService orderSyncService;
    private final WebStockSyncService stockSyncService;
    private final WebPriceSyncService priceSyncService;
    private final WebProductMatchService matchService;
    private final WebProductLinkRepository linkRepository;
    private final BranchRepository branchRepository;

    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest request) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", props.isEnabled());
        m.put("hasApiKey", props.hasApiKey());
        m.put("hasWebhookSecret", props.getWebhookSecret() != null && !props.getWebhookSecret().isBlank());
        m.put("baseUrl", props.getBaseUrl());
        m.put("channelCode", props.getChannelCode());
        try {
            Long bid = support.mainBranchId();
            m.put("branch", branchRepository.findById(bid).map(b -> b.getName()).orElse("#" + bid));
        } catch (Exception e) {
            m.put("branch", null);
        }
        m.put("webhookUrl", publicBase(request) + "/api/v1/webhooks/woo");
        m.put("syncStartAt", support.getSetting(WebOrderSyncService.KEY_SYNC_START_AT));
        m.put("lastOrderPullAt", support.getSetting(WebSyncSupport.KEY_ORDER_PULL_AT));
        m.put("lastStockSyncAt", support.getSetting(WebSyncSupport.KEY_STOCK_SYNC_AT));
        m.put("lastFullSyncAt", support.getSetting(WebSyncSupport.KEY_LAST_FULL_SYNC_AT));
        m.put("linkCount", linkRepository.count());
        m.put("recent", orderSyncService.recent().stream().map(WebSyncApiController::syncRow).toList());
        m.put("problems", orderSyncService.problems().stream().map(WebSyncApiController::syncRow).toList());
        return m;
    }

    @PostMapping("/test")
    public Map<String, Object> test() {
        wooClient.ping();
        return Map.of("message", "Kết nối website thành công.");
    }

    @PostMapping("/orders/pull")
    public WebOrderSyncService.PullResult pullOrders() {
        requireEnabled();
        return orderSyncService.pullRecent();
    }

    /** Nhập tay 1 đơn web theo số đơn (kể cả đơn đặt trước khi bật đồng bộ). */
    @PostMapping("/orders/import")
    public WebOrderSyncService.Result importOrder(@RequestBody Map<String, String> body) {
        requireEnabled();
        String ref = body.getOrDefault("number", "").trim().replaceFirst("^#", "");
        if (!ref.matches("\\d{1,12}")) throw new BusinessException("Số đơn web không hợp lệ: " + ref);
        return orderSyncService.syncById(Long.parseLong(ref), true);
    }

    @PostMapping("/stock/push-all")
    public Map<String, Object> pushAllStock() {
        requireKey();
        WebStockSyncService.PushResult s = stockSyncService.pushAll();
        WebPriceSyncService.PriceResult p = priceSyncService.pushAll();
        List<String> errors = new java.util.ArrayList<>(s.errors());
        errors.addAll(p.errors());
        return Map.of("checked", s.checked(), "pushed", s.pushed(), "priceChecked", p.checked(), "priceChanged", p.changed(), "errors", errors);
    }

    /** Xem trước: bật đồng bộ giá thì giá web nào sẽ đổi (chỉ đọc). */
    @GetMapping("/prices/preview")
    public Map<String, Object> pricePreview() {
        requireKey();
        return Map.of("enabled", props.isPriceSync(), "rows", priceSyncService.preview());
    }

    @GetMapping("/products")
    public Map<String, Object> products(@RequestParam(defaultValue = "false") boolean refresh) {
        requireKey();
        List<WebProductMatchService.Row> rows = matchService.preview(refresh);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rows", rows);
        m.put("loadedAt", matchService.cachedAt());
        m.put("linked", rows.stream().filter(r -> r.linkId() != null).count());
        m.put("total", rows.size());
        return m;
    }

    @PostMapping("/products/auto-match")
    public WebProductMatchService.AutoResult autoMatch() {
        requireKey();
        return matchService.autoMatch();
    }

    @PostMapping("/links")
    public Map<String, Object> link(@RequestBody Map<String, Object> body) {
        requireKey();
        String sku = String.valueOf(body.getOrDefault("sku", "")).trim();
        long pid = toLong(body.get("wooProductId"));
        long vid = toLong(body.get("wooVariationId"));
        if (sku.isEmpty() || pid <= 0) throw new BusinessException("Thiếu SKU OMS hoặc sản phẩm web.");
        List<String> errors = matchService.link(sku, pid, vid);
        return Map.of("message", errors.isEmpty() ? "Đã ghép và đẩy tồn kho lên web." : "Đã ghép, nhưng có lỗi khi cập nhật web.",
                "errors", errors);
    }

    @DeleteMapping("/links/{id}")
    public Map<String, Object> unlink(@PathVariable Long id) {
        List<String> errors = matchService.unlink(id);
        return Map.of("message", errors.isEmpty() ? "Đã bỏ ghép." : "Đã bỏ ghép, nhưng chưa xoá được SKU cũ trên web.", "errors", errors);
    }

    // ------------------------------------------------------------------

    /** Nhận đơn chỉ khi đồng bộ đã BẬT: tránh đặt mốc bắt đầu sớm (lúc thử) rồi sau này nhập lại cả loạt đơn đã làm tay. */
    private void requireEnabled() {
        requireKey();
        if (!props.isEnabled()) {
            throw new BusinessException("Đồng bộ website đang TẮT (app.woo.enabled=false): bật lên rồi mới nhận đơn web.");
        }
    }

    private void requireKey() {
        if (!props.hasApiKey()) {
            throw new BusinessException("Chưa cấu hình khoá API WooCommerce trên máy chủ OMS (xem docs/DONG_BO_WEBSITE.md).");
        }
    }

    private static Map<String, Object> syncRow(WebOrderSync s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wooOrderId", s.getWooOrderId());
        m.put("number", s.getWooNumber());
        m.put("orderCode", s.getOrderCode());
        m.put("wooStatus", s.getWooStatus());
        m.put("problem", s.getLastError());
        m.put("syncedAt", s.getSyncedAt());
        return m;
    }

    private static long toLong(Object o) {
        try {
            return o == null ? 0 : Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Địa chỉ công khai của OMS (sau nginx: dùng X-Forwarded-Proto/Host nếu có). */
    private static String publicBase(HttpServletRequest req) {
        String proto = Optional.ofNullable(req.getHeader("X-Forwarded-Proto")).orElse(req.getScheme());
        String host = Optional.ofNullable(req.getHeader("X-Forwarded-Host")).orElse(req.getHeader("Host"));
        if (host == null || host.isBlank()) host = req.getServerName();
        if (host.startsWith("localhost") || host.startsWith("127.")) return "https://oms.mechkey.vn";
        return proto + "://" + host;
    }
}
