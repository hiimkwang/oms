package com.oms.module.website.service;

import com.oms.module.product.entity.ProductVariant;
import com.oms.module.product.repository.ProductVariantRepository;
import com.oms.module.website.client.WooClient;
import com.oms.module.website.config.WooProperties;
import com.oms.module.website.entity.WebProductLink;
import com.oms.module.website.repository.WebProductLinkRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Đẩy giá bán khai trong OMS lên website (chủ shop đã chọn 04/12/2026: giá OMS = giá KHÁCH TRẢ).
 * - OMS chưa khai giá (0 / trống): không đụng giá web.
 * - Giá OMS thấp hơn giá gốc web -> ghi vào giá khuyến mãi, giá gốc (gạch ngang) giữ nguyên như chủ shop đặt trên web.
 * - Web chưa có giá gốc, hoặc giá OMS >= giá gốc -> ghi thành giá thường, bỏ giá khuyến mãi (không gạch ngang).
 * Flash Sale (plugin) tính % giảm từ giá gốc web nên không bị ảnh hưởng.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WebPriceSyncService {

    private final WooClient wooClient;
    private final WebProductLinkRepository linkRepository;
    private final ProductVariantRepository variantRepository;
    private final WooProperties props;

    public record PriceResult(int checked, int changed, List<String> errors) {
    }

    /** 1 dòng xem trước: giá web hiện tại và giá sẽ ghi (null = giữ nguyên). */
    public record PricePreview(String sku, String webName, BigDecimal omsPrice, BigDecimal webRegular, BigDecimal webSale,
                               BigDecimal newRegular, BigDecimal newSale, boolean change, BigDecimal customerPaysNow) {
    }

    /** Xem trước thay đổi giá nếu bật đồng bộ giá (chỉ đọc, không ghi web). */
    public List<PricePreview> preview() {
        List<WebProductLink> links = linkRepository.findAll();
        Map<Long, BigDecimal> prices = omsPrices(links);
        List<PricePreview> out = new ArrayList<>();
        Map<Long, List<WebProductLink>> byProduct = new LinkedHashMap<>();
        List<WebProductLink> simples = new ArrayList<>();
        for (WebProductLink l : links) {
            if (!prices.containsKey(l.getVariantId())) continue;
            if (l.isVariation()) byProduct.computeIfAbsent(l.getWooProductId(), k -> new ArrayList<>()).add(l);
            else simples.add(l);
        }
        List<Map.Entry<Long, List<WebProductLink>>> groups = new ArrayList<>(byProduct.entrySet());
        if (!simples.isEmpty()) groups.add(new java.util.AbstractMap.SimpleEntry<>(null, simples));
        for (Map.Entry<Long, List<WebProductLink>> g : groups) {
            Long pid = g.getKey();
            Map<Long, WebProductLink> byWooId = new LinkedHashMap<>();
            for (WebProductLink l : g.getValue()) byWooId.put(pid != null ? l.getWooVariationId() : l.getWooProductId(), l);
            List<JsonNode> rows = pid != null ? wooClient.variationPrices(pid, byWooId.keySet()) : wooClient.productPrices(byWooId.keySet());
            for (JsonNode r : rows) {
                WebProductLink l = byWooId.get(r.path("id").asLong());
                if (l == null) continue;
                BigDecimal target = prices.get(l.getVariantId());
                BigDecimal reg = num(r.path("regular_price").asText("")), sale = num(r.path("sale_price").asText(""));
                Map<String, Object> m = plan(0, target, reg, sale);
                BigDecimal newReg = m != null && m.containsKey("regular_price") ? target : null;
                BigDecimal newSale = m != null && m.containsKey("sale_price") && !"".equals(m.get("sale_price")) ? target : null;
                out.add(new PricePreview(l.getSku(), l.getWooName(), target, reg, sale, newReg, newSale, m != null,
                        sale != null ? sale : reg));
            }
        }
        return out;
    }

    /** Chỉ những cặp có giá OMS khác lần đẩy trước (chạy định kỳ, rẻ: chỉ đọc CSDL OMS). */
    public synchronized PriceResult pushChanged() {
        if (!props.isPriceSync()) return new PriceResult(0, 0, List.of());
        List<WebProductLink> links = linkRepository.findAll();
        Map<Long, BigDecimal> prices = omsPrices(links);
        List<WebProductLink> todo = links.stream().filter(l -> {
            BigDecimal p = prices.get(l.getVariantId());
            return p != null && (l.getLastPushedPrice() == null || l.getLastPushedPrice().compareTo(p) != 0);
        }).toList();
        return todo.isEmpty() ? new PriceResult(0, 0, List.of()) : push(todo, prices);
    }

    /** Đối chiếu lại toàn bộ với giá đang có trên web (mỗi đêm / nút đẩy toàn bộ / vừa ghép). */
    public synchronized PriceResult pushAll() {
        if (!props.isPriceSync()) return new PriceResult(0, 0, List.of());
        List<WebProductLink> links = linkRepository.findAll();
        return push(links, omsPrices(links));
    }

    public synchronized PriceResult pushLinks(List<WebProductLink> links) {
        if (!props.isPriceSync()) return new PriceResult(0, 0, List.of());
        return push(links, omsPrices(links));
    }

    /** Giá bán OMS > 0 theo variantId (biến thể chưa khai giá không có trong map). */
    private Map<Long, BigDecimal> omsPrices(List<WebProductLink> links) {
        Map<Long, BigDecimal> out = new HashMap<>();
        Set<Long> ids = links.stream().map(WebProductLink::getVariantId).collect(Collectors.toSet());
        if (ids.isEmpty()) return out;
        for (ProductVariant v : variantRepository.findAllById(ids)) {
            if (v.getPrice() != null && v.getPrice().signum() > 0) {
                out.put(v.getId(), v.getPrice().setScale(0, RoundingMode.HALF_UP));
            }
        }
        return out;
    }

    private PriceResult push(List<WebProductLink> links, Map<Long, BigDecimal> prices) {
        List<String> errors = new ArrayList<>();
        Map<Long, List<WebProductLink>> byProduct = new LinkedHashMap<>();
        List<WebProductLink> simples = new ArrayList<>();
        int checked = 0;
        for (WebProductLink l : links) {
            if (!prices.containsKey(l.getVariantId())) continue;
            checked++;
            if (l.isVariation()) byProduct.computeIfAbsent(l.getWooProductId(), k -> new ArrayList<>()).add(l);
            else simples.add(l);
        }
        int changed = 0;
        for (Map.Entry<Long, List<WebProductLink>> e : byProduct.entrySet()) {
            changed += pushGroup(e.getValue(), prices, errors, e.getKey());
        }
        if (!simples.isEmpty()) changed += pushGroup(simples, prices, errors, null);
        if (changed > 0 || !errors.isEmpty()) {
            log.info("Đẩy giá bán website: {} cặp có giá OMS, {} giá web đổi, {} lỗi", checked, changed, errors.size());
        }
        return new PriceResult(checked, changed, errors);
    }

    /** productId != null: các phân loại của 1 sản phẩm; null: nhóm sản phẩm đơn. */
    private int pushGroup(List<WebProductLink> group, Map<Long, BigDecimal> prices, List<String> errors, Long productId) {
        Map<Long, WebProductLink> byWooId = new LinkedHashMap<>();
        for (WebProductLink l : group) byWooId.put(productId != null ? l.getWooVariationId() : l.getWooProductId(), l);
        Map<Long, JsonNode> current = new HashMap<>();
        try {
            List<JsonNode> rows = productId != null
                    ? wooClient.variationPrices(productId, byWooId.keySet())
                    : wooClient.productPrices(byWooId.keySet());
            for (JsonNode r : rows) current.put(r.path("id").asLong(), r);
        } catch (Exception ex) {
            errors.add("Không đọc được giá web (" + group.get(0).getWooName() + "): " + ex.getMessage());
            return 0;
        }
        List<Map<String, Object>> payload = new ArrayList<>();
        List<WebProductLink> unchanged = new ArrayList<>();
        for (Map.Entry<Long, WebProductLink> e : byWooId.entrySet()) {
            JsonNode cur = current.get(e.getKey());
            if (cur == null) continue; // sản phẩm web đã bị xoá
            BigDecimal target = prices.get(e.getValue().getVariantId());
            Map<String, Object> m = plan(e.getKey(), target, num(cur.path("regular_price").asText("")), num(cur.path("sale_price").asText("")));
            if (m == null) unchanged.add(e.getValue());
            else payload.add(m);
        }
        for (WebProductLink l : unchanged) markPushed(l, prices.get(l.getVariantId()));
        if (payload.isEmpty()) return 0;
        List<JsonNode> results;
        try {
            results = productId != null ? wooClient.batchUpdateVariations(productId, payload) : wooClient.batchUpdateProducts(payload);
        } catch (Exception ex) {
            errors.add("Không ghi được giá web (" + group.get(0).getWooName() + "): " + ex.getMessage());
            return 0;
        }
        int ok = 0;
        for (JsonNode r : results) {
            WebProductLink l = byWooId.get(r.path("id").asLong());
            if (l == null) continue;
            if (r.has("error")) {
                errors.add("Giá \"" + l.getWooName() + "\": " + r.path("error").path("message").asText());
                continue;
            }
            markPushed(l, prices.get(l.getVariantId()));
            ok++;
        }
        return ok;
    }

    /**
     * Quyết định ghi gì lên web cho 1 sản phẩm. Trả về null nếu web đã đúng giá.
     * target: giá OMS (khách trả); regular/sale: giá gốc / giá KM đang có trên web (null = trống).
     */
    static Map<String, Object> plan(long wooId, BigDecimal target, BigDecimal regular, BigDecimal sale) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", wooId);
        String t = target.toPlainString();
        if (regular != null && target.compareTo(regular) < 0) {
            if (sale != null && sale.compareTo(target) == 0) return null;
            m.put("sale_price", t);
        } else {
            if (regular != null && regular.compareTo(target) == 0 && sale == null) return null;
            m.put("regular_price", t);
            m.put("sale_price", "");
        }
        return m;
    }

    private void markPushed(WebProductLink l, BigDecimal price) {
        if (price == null || (l.getLastPushedPrice() != null && l.getLastPushedPrice().compareTo(price) == 0)) return;
        l.setLastPushedPrice(price);
        linkRepository.save(l);
    }

    private static BigDecimal num(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            BigDecimal b = new BigDecimal(s.trim());
            return b.signum() > 0 ? b : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
