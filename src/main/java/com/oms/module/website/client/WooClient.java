package com.oms.module.website.client;

import com.oms.config.exception.BusinessException;
import com.oms.module.website.config.WooProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Gọi WooCommerce REST API v3 (/wp-json/wc/v3) bằng khoá Consumer Key/Secret (quyền Đọc/Ghi).
 * Không bao giờ ghi khoá ra log.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WooClient {

    private static final int PAGE_SIZE = 100;
    private static final int BATCH_SIZE = 100; // giới hạn của endpoint /batch
    private static final DateTimeFormatter ISO_GMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private final WooProperties props;
    private final ObjectMapper objectMapper;

    private volatile RestClient client;

    private RestClient client() {
        if (!props.hasApiKey()) {
            throw new BusinessException("Chưa cấu hình khoá API WooCommerce (WOO_CONSUMER_KEY / WOO_CONSUMER_SECRET).");
        }
        RestClient c = client;
        if (c == null) {
            synchronized (this) {
                if (client == null) {
                    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
                    JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
                    factory.setReadTimeout(Duration.ofSeconds(60));
                    String token = Base64.getEncoder().encodeToString(
                            (props.getConsumerKey() + ":" + props.getConsumerSecret()).getBytes(StandardCharsets.UTF_8));
                    client = RestClient.builder()
                            .requestFactory(factory)
                            .baseUrl(trimSlash(props.getBaseUrl()) + "/wp-json/wc/v3")
                            .defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + token)
                            .defaultHeader(HttpHeaders.USER_AGENT, "OMS-WooSync/1.0")
                            .build();
                }
                c = client;
            }
        }
        return c;
    }

    /** Thử kết nối: đọc 1 sản phẩm. Lỗi khoá / quyền / mạng sẽ ném BusinessException kèm lý do. */
    public void ping() {
        get("/products?per_page=1&_fields=id");
    }

    // ------------------------------------------------------------------ sản phẩm

    /** Toàn bộ sản phẩm (mọi trạng thái trừ thùng rác). */
    public List<JsonNode> listProducts() {
        return getAllPages("/products?status=any&per_page=" + PAGE_SIZE);
    }

    public List<JsonNode> listVariations(long productId) {
        return getAllPages("/products/" + productId + "/variations?per_page=" + PAGE_SIZE);
    }

    /** Giá hiện tại (id, regular_price, sale_price) của 1 số phân loại thuộc 1 sản phẩm. */
    public List<JsonNode> variationPrices(long productId, java.util.Collection<Long> variationIds) {
        return getAllPages("/products/" + productId + "/variations?per_page=" + PAGE_SIZE
                + "&_fields=id,regular_price,sale_price&include=" + joinIds(variationIds));
    }

    /** Giá hiện tại (id, regular_price, sale_price) của 1 số sản phẩm đơn. */
    public List<JsonNode> productPrices(java.util.Collection<Long> productIds) {
        return getAllPages("/products?status=any&per_page=" + PAGE_SIZE
                + "&_fields=id,regular_price,sale_price&include=" + joinIds(productIds));
    }

    /** SKU hiện tại (id, sku) của 1 số phân loại (productId != null) hoặc sản phẩm đơn (productId == null), đọc thẳng từ web. */
    public List<JsonNode> currentSkus(Long productId, java.util.Collection<Long> ids) {
        String base = productId != null ? "/products/" + productId + "/variations?" : "/products?status=any&";
        return getAllPages(base + "per_page=" + PAGE_SIZE + "&_fields=id,sku&include=" + joinIds(ids));
    }

    private static String joinIds(java.util.Collection<Long> ids) {
        return ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    }

    /**
     * Cập nhật hàng loạt sản phẩm đơn (simple). Mỗi phần tử là 1 Map {id, ...}.
     * Trả về kết quả từng dòng (dòng lỗi có trường "error").
     */
    public List<JsonNode> batchUpdateProducts(List<?> updates) {
        List<JsonNode> results = new ArrayList<>();
        for (List<?> chunk : chunks(updates)) {
            collectUpdates(post("/products/batch", java.util.Map.of("update", chunk)), results);
        }
        return results;
    }

    /** Cập nhật hàng loạt phân loại của 1 sản phẩm có biến thể. Trả về kết quả từng dòng. */
    public List<JsonNode> batchUpdateVariations(long productId, List<?> updates) {
        List<JsonNode> results = new ArrayList<>();
        for (List<?> chunk : chunks(updates)) {
            collectUpdates(post("/products/" + productId + "/variations/batch", java.util.Map.of("update", chunk)), results);
        }
        return results;
    }

    private static void collectUpdates(JsonNode resp, List<JsonNode> out) {
        if (resp != null && resp.path("update").isArray()) {
            resp.path("update").forEach(out::add);
        }
    }

    // ------------------------------------------------------------------ đơn hàng

    /** Đơn có thay đổi sau mốc thời gian (giờ GMT), cũ trước mới sau. */
    public List<JsonNode> listOrdersModifiedAfter(Instant after) {
        return getAllPages("/orders?per_page=50&orderby=modified&order=asc&dates_are_gmt=true&modified_after="
                + ISO_GMT.format(after));
    }

    public JsonNode getOrder(long orderId) {
        return get("/orders/" + orderId);
    }

    // ------------------------------------------------------------------ nội bộ

    private List<JsonNode> getAllPages(String path) {
        int perPage = path.contains("per_page=50") ? 50 : PAGE_SIZE;
        List<JsonNode> all = new ArrayList<>();
        for (int page = 1; page <= 200; page++) {
            JsonNode arr = get(path + "&page=" + page);
            if (arr == null || !arr.isArray() || arr.isEmpty()) break;
            arr.forEach(all::add);
            if (arr.size() < perPage) break;
        }
        return all;
    }

    private JsonNode get(String path) {
        try {
            String body = client().get().uri(path).accept(MediaType.APPLICATION_JSON).retrieve().body(String.class);
            return body == null ? null : objectMapper.readTree(body);
        } catch (RestClientResponseException e) {
            throw new BusinessException("Website trả lỗi " + e.getStatusCode().value() + " khi đọc " + stripQuery(path)
                    + ": " + shortBody(e.getResponseBodyAsString()));
        }
    }

    private JsonNode post(String path, Object payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            String body = client().post().uri(path).contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON).body(json).retrieve().body(String.class);
            return body == null ? null : objectMapper.readTree(body);
        } catch (RestClientResponseException e) {
            throw new BusinessException("Website trả lỗi " + e.getStatusCode().value() + " khi ghi " + stripQuery(path)
                    + ": " + shortBody(e.getResponseBodyAsString()));
        }
    }

    private static <T> List<List<T>> chunks(List<T> list) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += BATCH_SIZE) {
            out.add(list.subList(i, Math.min(list.size(), i + BATCH_SIZE)));
        }
        return out;
    }

    private static String trimSlash(String s) {
        String r = s == null ? "" : s.trim();
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r;
    }

    private static String stripQuery(String path) {
        int i = path.indexOf('?');
        return i >= 0 ? path.substring(0, i) : path;
    }

    private static String shortBody(String s) {
        if (s == null) return "";
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
