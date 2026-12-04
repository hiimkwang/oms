package com.oms.module.website.service;

import com.oms.module.inventory.repository.InventoryRepository;
import com.oms.module.website.client.WooClient;
import com.oms.module.website.entity.WebProductLink;
import com.oms.module.website.repository.WebProductLinkRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Đẩy số "có thể bán" của chi nhánh chính lên website (OMS là sổ gốc, web chỉ hiển thị).
 * Luôn GHI ĐÈ số tuyệt đối nên gửi lại bao nhiêu lần cũng không sai.
 * Hết hàng (0) -> WooCommerce tự chuyển "Hết hàng" (backorders = no).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WebStockSyncService {

    /** Lùi mốc quét lại 2 phút để không sót giao dịch ghi kho commit chậm hơn lúc quét. */
    private static final int OVERLAP_MINUTES = 2;

    private final WooClient wooClient;
    private final WebProductLinkRepository linkRepository;
    private final InventoryRepository inventoryRepository;
    private final WebSyncSupport support;

    public record PushResult(int checked, int pushed, List<String> errors) {
    }

    /** Chỉ đẩy các sản phẩm đã ghép có tồn kho thay đổi kể từ lần trước (chạy định kỳ). */
    public synchronized PushResult pushChanged() {
        LocalDateTime runStart = LocalDateTime.now();
        Long branchId = support.mainBranchId();
        String last = support.getSetting(WebSyncSupport.KEY_STOCK_SYNC_AT);
        LocalDateTime since = last != null ? LocalDateTime.parse(last).minusMinutes(OVERLAP_MINUTES) : runStart.minusDays(1);

        List<Long> changed = inventoryRepository.findVariantIdsChangedSince(branchId, since);
        List<WebProductLink> links = new ArrayList<>(changed.isEmpty() ? List.of() : linkRepository.findByVariantIdIn(changed));
        // Ghép mới mà chưa từng đẩy -> đẩy luôn
        for (WebProductLink l : linkRepository.findAll()) {
            if (l.getLastPushedStock() == null && links.stream().noneMatch(x -> x.getId().equals(l.getId()))) {
                links.add(l);
            }
        }
        PushResult r = push(links, branchId, false);
        if (r.errors().isEmpty()) {
            support.putSetting(WebSyncSupport.KEY_STOCK_SYNC_AT, runStart.toString(), "Mốc đẩy tồn kho lên website gần nhất");
        }
        return r;
    }

    /** Đẩy lại TOÀN BỘ sản phẩm đã ghép (đối chiếu mỗi đêm / nút "Đồng bộ tồn kho ngay"). */
    public synchronized PushResult pushAll() {
        Long branchId = support.mainBranchId();
        PushResult r = push(linkRepository.findAll(), branchId, true);
        support.putSetting(WebSyncSupport.KEY_LAST_FULL_SYNC_AT, LocalDateTime.now().toString(), "Lần đối chiếu toàn bộ tồn kho website gần nhất");
        return r;
    }

    /** Đẩy tồn cho 1 nhóm link cụ thể (vừa ghép xong). */
    public synchronized PushResult pushLinks(List<WebProductLink> links) {
        return push(links, support.mainBranchId(), true);
    }

    private PushResult push(List<WebProductLink> links, Long branchId, boolean force) {
        List<String> errors = new ArrayList<>();
        // Gom theo sản phẩm web: phân loại đi theo sản phẩm cha, sản phẩm đơn gom chung 1 lô
        Map<Long, List<WebProductLink>> variationsByProduct = new LinkedHashMap<>();
        List<WebProductLink> simples = new ArrayList<>();
        Map<WebProductLink, Integer> targets = new LinkedHashMap<>();

        for (WebProductLink l : links) {
            int qty = support.availableForWeb(l.getVariantId(), branchId);
            if (!force && l.getLastPushedStock() != null && l.getLastPushedStock() == qty) continue;
            targets.put(l, qty);
            if (l.isVariation()) variationsByProduct.computeIfAbsent(l.getWooProductId(), k -> new ArrayList<>()).add(l);
            else simples.add(l);
        }

        int pushed = 0;
        for (Map.Entry<Long, List<WebProductLink>> e : variationsByProduct.entrySet()) {
            pushed += sendBatch(e.getValue(), targets, errors, true, e.getKey());
        }
        if (!simples.isEmpty()) {
            pushed += sendBatch(simples, targets, errors, false, null);
        }
        if (pushed > 0 || !errors.isEmpty()) {
            log.info("Đẩy tồn kho website: {} dòng thay đổi, {} thành công, {} lỗi", targets.size(), pushed, errors.size());
        }
        return new PushResult(links.size(), pushed, errors);
    }

    private int sendBatch(List<WebProductLink> group, Map<WebProductLink, Integer> targets, List<String> errors,
                          boolean variations, Long productId) {
        List<Map<String, Object>> payload = new ArrayList<>();
        Map<Long, WebProductLink> byWooId = new LinkedHashMap<>();
        for (WebProductLink l : group) {
            long wooId = variations ? l.getWooVariationId() : l.getWooProductId();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", wooId);
            m.put("manage_stock", true);
            m.put("stock_quantity", targets.get(l));
            m.put("backorders", "no");
            payload.add(m);
            byWooId.put(wooId, l);
        }
        List<JsonNode> results;
        try {
            results = variations ? wooClient.batchUpdateVariations(productId, payload) : wooClient.batchUpdateProducts(payload);
        } catch (Exception ex) {
            String name = group.isEmpty() ? "" : group.get(0).getWooName();
            errors.add("Không đẩy được tồn kho " + (variations ? "sản phẩm \"" + name + "\"" : "sản phẩm đơn") + ": " + ex.getMessage());
            return 0;
        }
        int ok = 0;
        LocalDateTime now = LocalDateTime.now();
        for (JsonNode res : results) {
            long id = res.path("id").asLong();
            WebProductLink l = byWooId.get(id);
            if (l == null) continue;
            if (res.has("error")) {
                errors.add(l.getWooName() + ": " + res.path("error").path("message").asText());
                continue;
            }
            l.setLastPushedStock(targets.get(l));
            l.setLastPushedAt(now);
            linkRepository.save(l);
            ok++;
        }
        return ok;
    }
}
