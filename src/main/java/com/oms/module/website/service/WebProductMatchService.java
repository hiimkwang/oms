package com.oms.module.website.service;

import com.oms.config.exception.BusinessException;
import com.oms.module.product.entity.Product;
import com.oms.module.product.entity.ProductVariant;
import com.oms.module.product.repository.ProductVariantRepository;
import com.oms.module.website.client.WooClient;
import com.oms.module.website.entity.WebProductLink;
import com.oms.module.website.repository.WebProductLinkRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Ghép biến thể OMS với sản phẩm / phân loại trên website.
 * <ul>
 *   <li>Trùng SKU (hoặc mã vạch OMS = SKU web) -> ghép chắc chắn.</li>
 *   <li>Không trùng SKU -> so tên (bỏ dấu). Mã model (F75, HI75C, SC580...) phải khớp, nếu không điểm bị hạ mạnh.</li>
 *   <li>Chỉ tự ghép khi điểm cao và bỏ xa lựa chọn thứ hai; còn lại để chủ shop duyệt trên trang Đồng bộ website.</li>
 * </ul>
 * Ghép xong: web chưa có SKU thì điền SKU của OMS lên web, rồi đẩy tồn kho ngay.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WebProductMatchService {

    /** Từ chung chung, không giúp phân biệt sản phẩm. */
    private static final Set<String> STOP_WORDS = Set.of(
            "ban", "phim", "co", "chuot", "tai", "nghe", "gaming", "khong", "day", "mau", "phien",
            "va", "cho", "hang", "chinh", "mac", "dinh", "loai", "kieu", "bo", "san", "pham", "the",
            "leobog", "switch", "linear", "tactile");
    /** Cách viết khác nhau của cùng 1 thứ giữa web và OMS (sau khi bỏ dấu, viết thường). */
    private static final String[][] SYNONYMS = {
            {" grey wood ", " greywood "}, {" gray wood ", " greywood "}, {" glacir ", " glacier "},
            {" star vector ", " seiya "}};
    private static final Set<String> MODEL_SUFFIXES = Set.of("max", "pro", "se", "mini", "plus", "lite", "ultra");
    /** Điểm tuyệt đối (trùng hết từ khoá + model): tự ghép dù cặp kế tiếp sát điểm. */
    static final double EXACT_SCORE = 0.999;
    static final double AUTO_SCORE = 0.80;
    static final double AUTO_MARGIN = 0.08;
    private static final double SUGGEST_SCORE = 0.35;
    private static final long CACHE_MS = 10 * 60 * 1000L;

    private final WooClient wooClient;
    private final WebProductLinkRepository linkRepository;
    private final ProductVariantRepository variantRepository;
    private final WebStockSyncService stockSyncService;
    private final WebPriceSyncService priceSyncService;
    private final PlatformTransactionManager txManager;

    private volatile List<WebItem> cachedWeb;
    private volatile long cachedAt;

    /** 1 sản phẩm đơn hoặc 1 phân loại trên web. */
    public record WebItem(long productId, long variationId, String name, String sku, Integer stock,
                          String status, String permalink, List<String> options, String regularPrice, String salePrice) {
        String key() {
            return productId + ":" + variationId;
        }
    }

    /** noConflict: từ khoá bên này nằm trọn trong bên kia (không có màu/switch trái nhau) - điều kiện để tự ghép theo tên. */
    public record Candidate(Long variantId, String sku, String name, double score, String reason, boolean noConflict) {
    }

    public record Row(WebItem web, Long linkId, Long linkedVariantId, String linkedSku, String linkedName,
                      Integer lastPushedStock, List<Candidate> candidates) {
    }

    public record AutoResult(int linked, int bySku, int byName, int needReview, List<String> errors) {
    }

    private record OmsItem(Long variantId, String sku, String name, Set<String> codes,
                           Set<String> tokens, Set<String> models) {
    }

    // ------------------------------------------------------------------ đọc dữ liệu

    /** Toàn bộ sản phẩm đơn + phân loại trên web (có cache 10 phút, refresh = tải lại). */
    public List<WebItem> webItems(boolean refresh) {
        List<WebItem> c = cachedWeb;
        if (!refresh && c != null && System.currentTimeMillis() - cachedAt < CACHE_MS) return c;
        List<WebItem> out = new ArrayList<>();
        for (JsonNode p : wooClient.listProducts()) {
            String type = p.path("type").asText("");
            long pid = p.path("id").asLong();
            String pname = cleanHtml(p.path("name").asText(""));
            String status = p.path("status").asText("");
            String link = p.path("permalink").asText("");
            if ("variable".equals(type)) {
                for (JsonNode v : wooClient.listVariations(pid)) {
                    List<String> opts = new ArrayList<>();
                    v.path("attributes").forEach(a -> {
                        String o = a.path("option").asText("");
                        if (!o.isBlank()) opts.add(o);
                    });
                    String vname = pname + (opts.isEmpty() ? "" : " - " + String.join(", ", opts));
                    out.add(new WebItem(pid, v.path("id").asLong(), vname, v.path("sku").asText(""),
                            v.path("stock_quantity").isNumber() ? v.path("stock_quantity").asInt() : null,
                            v.path("status").asText(status), link, opts,
                            v.path("regular_price").asText(""), v.path("sale_price").asText("")));
                }
            } else if ("simple".equals(type)) {
                out.add(new WebItem(pid, 0, pname, p.path("sku").asText(""),
                        p.path("stock_quantity").isNumber() ? p.path("stock_quantity").asInt() : null, status, link,
                        List.of(), p.path("regular_price").asText(""), p.path("sale_price").asText("")));
            }
        }
        cachedWeb = out;
        cachedAt = System.currentTimeMillis();
        return out;
    }

    public List<Row> preview(boolean refresh) {
        List<WebItem> web = webItems(refresh);
        List<OmsItem> oms = omsItemsTx();
        Map<Long, OmsItem> omsById = oms.stream().collect(Collectors.toMap(OmsItem::variantId, o -> o, (a, b) -> a));
        Map<String, WebProductLink> linkByKey = new HashMap<>();
        Set<Long> linkedVariants = new HashSet<>();
        for (WebProductLink l : linkRepository.findAll()) {
            linkByKey.put(l.getWooProductId() + ":" + l.getWooVariationId(), l);
            linkedVariants.add(l.getVariantId());
        }
        Map<String, List<OmsItem>> index = buildIndex(oms);
        List<Row> rows = new ArrayList<>();
        for (WebItem w : web) {
            WebProductLink l = linkByKey.get(w.key());
            List<Candidate> cands = l != null ? List.of()
                    : candidates(w, oms, index, linkedVariants).stream().limit(3).toList();
            OmsItem linked = l != null ? omsById.get(l.getVariantId()) : null;
            rows.add(new Row(w, l != null ? l.getId() : null, l != null ? l.getVariantId() : null,
                    l != null ? l.getSku() : null, linked != null ? linked.name() : null,
                    l != null ? l.getLastPushedStock() : null, cands));
        }
        return rows;
    }

    // ------------------------------------------------------------------ ghép tự động

    /** Tự ghép những cặp chắc chắn (trùng SKU / tên rất giống), rồi điền SKU + đẩy tồn cho các cặp mới. */
    public synchronized AutoResult autoMatch() {
        List<WebItem> web = webItems(true);
        List<WebProductLink> created = new ArrayList<>();
        int bySku = 0, byName = 0, review = 0;
        List<String> errors = new ArrayList<>();

        List<OmsItem> oms = omsItemsTx();
        Set<String> linkedWeb = new HashSet<>();
        Set<Long> linkedVariants = new HashSet<>();
        for (WebProductLink l : linkRepository.findAll()) {
            linkedWeb.add(l.getWooProductId() + ":" + l.getWooVariationId());
            linkedVariants.add(l.getVariantId());
        }
        Map<String, List<OmsItem>> index = buildIndex(oms);

        // Gom mọi cặp đủ điểm rồi chọn tham lam theo điểm cao nhất, mỗi bên chỉ dùng 1 lần
        record Pair(WebItem w, Candidate c, double margin) {
        }
        List<Pair> pairs = new ArrayList<>();
        for (WebItem w : web) {
            if (linkedWeb.contains(w.key())) continue;
            List<Candidate> cs = candidates(w, oms, index, linkedVariants);
            if (cs.isEmpty()) continue;
            Candidate best = cs.get(0);
            double margin = cs.size() > 1 ? best.score() - cs.get(1).score() : 1.0;
            boolean sure = "trùng SKU".equals(best.reason()) || (best.noConflict() && best.score() >= AUTO_SCORE && margin >= AUTO_MARGIN)
                    || (best.score() >= EXACT_SCORE && margin > 0);
            if (sure) pairs.add(new Pair(w, best, margin));
            else if (best.score() >= SUGGEST_SCORE) review++;
        }
        pairs.sort(Comparator.comparingDouble((Pair p) -> p.c().score()).reversed());
        for (Pair p : pairs) {
            if (linkedWeb.contains(p.w().key()) || linkedVariants.contains(p.c().variantId())) {
                review++;
                continue;
            }
            WebProductLink l = linkRepository.save(WebProductLink.builder()
                    .variantId(p.c().variantId()).sku(p.c().sku())
                    .wooProductId(p.w().productId()).wooVariationId(p.w().variationId())
                    .wooName(p.w().name()).build());
            created.add(l);
            linkedWeb.add(p.w().key());
            linkedVariants.add(p.c().variantId());
            if ("trùng SKU".equals(p.c().reason())) bySku++;
            else byName++;
        }
        if (!created.isEmpty()) {
            errors.addAll(pushSkuIfMissing(created, web));
            errors.addAll(stockSyncService.pushLinks(created).errors());
            errors.addAll(priceSyncService.pushLinks(created).errors());
        }
        log.info("Tự ghép sản phẩm web: {} cặp mới ({} theo SKU, {} theo tên), {} cần duyệt", created.size(), bySku, byName, review);
        return new AutoResult(created.size(), bySku, byName, review, errors);
    }

    // ------------------------------------------------------------------ ghép / bỏ ghép tay

    /** Ghép tay 1 biến thể OMS (theo SKU) với 1 sản phẩm/phân loại web. Thay thế ghép cũ của cả hai bên nếu có. */
    public synchronized List<String> link(String omsSku, long wooProductId, long wooVariationId) {
        ProductVariant v = variantRepository.findBySku(omsSku == null ? "" : omsSku.trim())
                .orElseThrow(() -> new BusinessException("Không tìm thấy sản phẩm OMS có SKU: " + omsSku));
        List<String> errors = new ArrayList<>();
        // Ghép cũ của 2 bên bị thay thế: SKU do OMS tự điền theo ghép cũ phải xoá, kẻo web giữ SKU sai
        List<WebProductLink> old = new ArrayList<>();
        linkRepository.findByVariantId(v.getId()).ifPresent(old::add);
        linkRepository.findByWooProductIdAndWooVariationId(wooProductId, wooVariationId)
                .filter(x -> old.stream().noneMatch(o -> o.getId().equals(x.getId()))).ifPresent(old::add);
        boolean cleared = false;
        for (WebProductLink o : old) {
            cleared |= clearWrittenSku(o, errors);
            linkRepository.delete(o);
        }
        linkRepository.flush();
        List<WebItem> web = webItems(cleared);
        WebItem w = web.stream()
                .filter(x -> x.productId() == wooProductId && x.variationId() == wooVariationId)
                .findFirst().orElse(null);
        WebProductLink l = linkRepository.save(WebProductLink.builder()
                .variantId(v.getId()).sku(v.getSku())
                .wooProductId(wooProductId).wooVariationId(wooVariationId)
                .wooName(w != null ? w.name() : null).build());
        errors.addAll(pushSkuIfMissing(List.of(l), web));
        errors.addAll(stockSyncService.pushLinks(List.of(l)).errors());
        errors.addAll(priceSyncService.pushLinks(List.of(l)).errors());
        return errors;
    }

    /** Bỏ ghép; nếu SKU trên web là do OMS tự điền thì xoá lại (SKU chủ shop tự nhập thì giữ nguyên). */
    public synchronized List<String> unlink(Long linkId) {
        List<String> errors = new ArrayList<>();
        linkRepository.findById(linkId).ifPresent(l -> {
            clearWrittenSku(l, errors);
            linkRepository.delete(l);
        });
        return errors;
    }

    private boolean clearWrittenSku(WebProductLink l, List<String> errors) {
        if (!Boolean.TRUE.equals(l.getSkuWritten())) return false;
        long wooId = l.isVariation() ? l.getWooVariationId() : l.getWooProductId();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", wooId);
        m.put("sku", "");
        try {
            // Chỉ xoá khi web vẫn đúng SKU OMS đã điền: chủ shop sửa SKU trên web sau đó thì giữ nguyên
            String now = currentSkus(l.isVariation() ? l.getWooProductId() : null, List.of(wooId)).get(wooId);
            if (now == null || !now.trim().equalsIgnoreCase(l.getSku() == null ? "" : l.getSku().trim())) return false;
            List<JsonNode> res = l.isVariation()
                    ? wooClient.batchUpdateVariations(l.getWooProductId(), List.of(m))
                    : wooClient.batchUpdateProducts(List.of(m));
            for (JsonNode r : res) {
                if (r.has("error")) errors.add("Xoá SKU cũ trên web (" + l.getWooName() + "): " + r.path("error").path("message").asText());
            }
        } catch (Exception ex) {
            errors.add("Không xoá được SKU cũ trên web (" + l.getWooName() + "): " + ex.getMessage());
            return false;
        }
        cachedWeb = null;
        return true;
    }

    // ------------------------------------------------------------------ điền SKU lên web

    /** SKU đang có trên web (đọc thẳng, không dùng bộ nhớ đệm), theo ID sản phẩm/phân loại web. */
    private Map<Long, String> currentSkus(Long productId, Collection<Long> ids) {
        Map<Long, String> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        for (JsonNode r : wooClient.currentSkus(productId, ids)) out.put(r.path("id").asLong(), r.path("sku").asText(""));
        return out;
    }

    /**
     * Web chưa có SKU -> điền SKU của OMS (chỉ điền chỗ trống, không bao giờ ghi đè SKU web đang có).
     * "Trống" được kiểm tra lại ngay trên web trước khi ghi (bộ nhớ đệm danh sách web có thể cũ tới 10 phút).
     */
    private List<String> pushSkuIfMissing(List<WebProductLink> links, List<WebItem> web) {
        Map<String, WebItem> byKey = web.stream().collect(Collectors.toMap(WebItem::key, w -> w, (a, b) -> a));
        Map<Long, List<WebProductLink>> wanted = new LinkedHashMap<>(); // productId (0 = sản phẩm đơn) -> cặp cần điền
        for (WebProductLink l : links) {
            WebItem w = byKey.get(l.getWooProductId() + ":" + l.getWooVariationId());
            if (w == null || (w.sku() != null && !w.sku().isBlank()) || l.getSku() == null || l.getSku().isBlank()) continue;
            wanted.computeIfAbsent(l.isVariation() ? l.getWooProductId() : 0L, k -> new ArrayList<>()).add(l);
        }
        List<String> errors = new ArrayList<>();
        Map<Long, List<Map<String, Object>>> variations = new LinkedHashMap<>();
        List<Map<String, Object>> simples = new ArrayList<>();
        Map<Long, String> nameById = new HashMap<>();
        Map<Long, WebProductLink> linkById = new HashMap<>();
        for (Map.Entry<Long, List<WebProductLink>> g : wanted.entrySet()) {
            Long pid = g.getKey() == 0L ? null : g.getKey();
            Map<Long, WebProductLink> byId = new LinkedHashMap<>();
            for (WebProductLink l : g.getValue()) byId.put(pid != null ? l.getWooVariationId() : l.getWooProductId(), l);
            Map<Long, String> now;
            try {
                now = currentSkus(pid, byId.keySet());
            } catch (Exception ex) {
                errors.add("Không đọc được SKU hiện tại trên web, chưa điền SKU: " + ex.getMessage());
                continue;
            }
            for (Map.Entry<Long, WebProductLink> e : byId.entrySet()) {
                String cur = now.get(e.getKey());
                if (cur == null || !cur.isBlank()) continue; // đã bị xoá, hoặc chủ shop vừa tự nhập SKU
                WebProductLink l = e.getValue();
                nameById.put(e.getKey(), l.getWooName());
                linkById.put(e.getKey(), l);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.getKey());
                m.put("sku", l.getSku());
                if (pid != null) variations.computeIfAbsent(pid, k -> new ArrayList<>()).add(m);
                else simples.add(m);
            }
        }
        List<JsonNode> results = new ArrayList<>();
        try {
            for (Map.Entry<Long, List<Map<String, Object>>> e : variations.entrySet()) {
                results.addAll(wooClient.batchUpdateVariations(e.getKey(), e.getValue()));
            }
            if (!simples.isEmpty()) results.addAll(wooClient.batchUpdateProducts(simples));
        } catch (Exception ex) {
            errors.add("Không điền được SKU lên web: " + ex.getMessage());
        }
        int ok = 0;
        for (JsonNode r : results) {
            if (r.has("error")) {
                errors.add("Điền SKU cho \"" + nameById.getOrDefault(r.path("id").asLong(), "#" + r.path("id").asLong())
                        + "\": " + r.path("error").path("message").asText());
            } else {
                ok++;
                WebProductLink l = linkById.get(r.path("id").asLong());
                if (l != null) {
                    l.setSkuWritten(true);
                    linkRepository.save(l);
                }
            }
        }
        if (ok > 0) {
            log.info("Đã điền SKU OMS cho {} sản phẩm/phân loại trên web", ok);
            cachedWeb = null; // SKU trên web đã đổi
        }
        return errors;
    }

    // ------------------------------------------------------------------ chấm điểm

    /** Đọc biến thể OMS trong 1 giao dịch chỉ-đọc (cần nạp product + barcodes lazy). */
    private List<OmsItem> omsItemsTx() {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return tx.execute(st -> omsItems());
    }

    private List<OmsItem> omsItems() {
        List<OmsItem> out = new ArrayList<>();
        for (ProductVariant v : variantRepository.findAll()) {
            if (v.getSku() == null || v.getSku().isBlank()) continue;
            Product p = v.getProduct();
            String vn = v.getVariantName();
            String name = (p != null ? p.getName() : "")
                    + (vn != null && !vn.isBlank() && !"mặc định".equalsIgnoreCase(vn.trim()) ? " - " + vn : "");
            Set<String> codes = new HashSet<>();
            codes.add(v.getSku().trim().toLowerCase(Locale.ROOT));
            if (v.getBarcodes() != null) {
                v.getBarcodes().stream().filter(b -> b != null && !b.isBlank())
                        .forEach(b -> codes.add(b.trim().toLowerCase(Locale.ROOT)));
            }
            Set<String> tokens = tokens(name);
            out.add(new OmsItem(v.getId(), v.getSku(), name, codes, tokens, models(tokens)));
        }
        return out;
    }

    private static Map<String, List<OmsItem>> buildIndex(List<OmsItem> oms) {
        Map<String, List<OmsItem>> idx = new HashMap<>();
        for (OmsItem o : oms) for (String t : o.tokens()) idx.computeIfAbsent(t, k -> new ArrayList<>()).add(o);
        return idx;
    }

    private List<Candidate> candidates(WebItem w, List<OmsItem> oms, Map<String, List<OmsItem>> index, Set<Long> taken) {
        List<Candidate> out = new ArrayList<>();
        String wsku = w.sku() == null ? "" : w.sku().trim().toLowerCase(Locale.ROOT);
        if (!wsku.isEmpty()) {
            for (OmsItem o : oms) {
                if (o.codes().contains(wsku) && !taken.contains(o.variantId())) {
                    out.add(new Candidate(o.variantId(), o.sku(), o.name(), 1.0, "trùng SKU", true));
                }
            }
            if (out.size() > 1) {
                // Mã chung cho nhiều phân loại OMS (vd mã vạch hãng dùng chung các màu): không tự ghép, để người chọn
                return out.stream().map(c -> new Candidate(c.variantId(), c.sku(), c.name(), 0.9, "trùng mã chung nhiều SP", false))
                        .toList();
            }
            if (!out.isEmpty()) return out;
        }
        Set<String> wt = tokens(w.name());
        Set<String> wm = models(wt);
        refineModelsByOptions(wt, wm, w.options());
        Set<OmsItem> pool = new LinkedHashSet<>();
        for (String t : wt) pool.addAll(index.getOrDefault(t, List.of()));
        for (OmsItem o : pool) {
            if (taken.contains(o.variantId())) continue;
            double s = score(wt, wm, o.tokens(), o.models());
            boolean noConflict = wt.containsAll(o.tokens()) || o.tokens().containsAll(wt);
            if (s >= SUGGEST_SCORE) out.add(new Candidate(o.variantId(), o.sku(), o.name(), round(s), "giống tên", noConflict));
        }
        out.sort(Comparator.comparingDouble(Candidate::score).reversed());
        return out;
    }

    /** Dice trên từ khoá, nhân hệ số khớp mã model (khác model -> điểm còn ~40%). */
    static double score(Set<String> a, Set<String> am, Set<String> b, Set<String> bm) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        long inter = a.stream().filter(b::contains).count();
        double dice = 2.0 * inter / (a.size() + b.size());
        double modelSim;
        if (am.isEmpty() && bm.isEmpty()) modelSim = 1.0;
        else if (am.isEmpty() || bm.isEmpty()) modelSim = 0.6;
        else {
            long mi = am.stream().filter(bm::contains).count();
            Set<String> union = new HashSet<>(am);
            union.addAll(bm);
            modelSim = (double) mi / union.size();
        }
        return dice * (0.4 + 0.6 * modelSim);
    }

    /**
     * Tên sản phẩm cha trên web có thể gộp nhiều model ("AULA SC580 - SC580SE"); phân loại mới nói rõ model nào.
     * Model trong phân loại là bản cụ thể của model ở tên cha (cùng tiền tố) -> chỉ giữ model của phân loại.
     * Mã khác loại (switch "V3", "X3"...) không cùng tiền tố với model cha nên không bị đụng tới.
     */
    static void refineModelsByOptions(Set<String> tokens, Set<String> models, List<String> options) {
        if (options == null || options.isEmpty() || models.isEmpty()) return;
        Set<String> optModels = models(tokens(String.join(" ", options)));
        for (String om : optModels) {
            List<String> replaced = models.stream().filter(pm -> pm.startsWith(om) || om.startsWith(pm)).toList();
            if (replaced.isEmpty()) continue;
            replaced.forEach(pm -> {
                models.remove(pm);
                tokens.remove(pm);
            });
            models.add(om);
            tokens.add(om);
        }
    }

    static Set<String> tokens(String name) {
        Set<String> out = new LinkedHashSet<>();
        String n = " " + WebSyncSupport.normalize(name) + " ";
        for (String[] syn : SYNONYMS) n = n.replace(syn[0], syn[1]);
        // "F75 Max", "SC580 SE", "F108 Pro": hậu tố đứng ngay sau mã model là 1 phần của model (F75 Max ≠ F75)
        String[] words = n.trim().split(" ");
        List<String> merged = new ArrayList<>();
        for (String t : words) {
            int last = merged.size() - 1;
            if (last >= 0 && MODEL_SUFFIXES.contains(t) && isModel(merged.get(last))) merged.set(last, merged.get(last) + t);
            else merged.add(t);
        }
        for (String t : merged) {
            if (t.isEmpty() || STOP_WORDS.contains(t)) continue;
            out.add(t);
        }
        return out;
    }

    /** Mã model: từ có cả chữ lẫn số (f75, hi75c, sc580) hoặc số >= 2 chữ số (75, 108). */
    static Set<String> models(Set<String> tokens) {
        Set<String> out = new HashSet<>();
        for (String t : tokens) {
            if (isModel(t)) out.add(t);
        }
        return out;
    }

    private static boolean isModel(String t) {
        boolean digit = t.chars().anyMatch(Character::isDigit);
        boolean letter = t.chars().anyMatch(Character::isLetter);
        return (digit && letter) || (digit && t.length() >= 2);
    }

    private static double round(double d) {
        return Math.round(d * 100) / 100.0;
    }

    private static String cleanHtml(String s) {
        return s == null ? "" : s.replace("&#8211;", "–").replace("&#8212;", "—").replace("&amp;", "&")
                .replace("&#038;", "&").replace("&quot;", "\"").replace("&#8217;", "’");
    }

    public LocalDateTime cachedAt() {
        return cachedWeb == null ? null
                : LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(cachedAt), java.time.ZoneId.systemDefault());
    }
}
