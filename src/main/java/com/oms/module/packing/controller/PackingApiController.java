package com.oms.module.packing.controller;

import com.oms.module.order.entity.Order;
import com.oms.module.packing.dto.PackingItemRequest;
import com.oms.module.packing.dto.PackingOrderRequest;
import com.oms.module.packing.dto.PackingOrderResponse;
import com.oms.module.packing.dto.PackingRecipientRequest;
import com.oms.module.packing.dto.PackingVideoRequest;
import com.oms.module.packing.service.PackingService;
import com.oms.module.product.entity.ProductVariant;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/packing")
@RequiredArgsConstructor
public class PackingApiController {

    private final PackingService packingService;
    private final com.oms.module.website.config.WooProperties wooProperties;

    /** Kiểm tra vận đơn đã có đơn chưa (để cảnh báo trùng, không tự tạo lại). */
    @GetMapping("/orders/by-tracking/{trackingCode}")
    public ResponseEntity<Map<String, Object>> byTracking(@PathVariable String trackingCode) {
        Order o = packingService.findByTracking(trackingCode);
        Map<String, Object> body = new LinkedHashMap<>();
        if (o == null) {
            body.put("exists", false);
        } else {
            body.put("exists", true);
            body.put("orderCode", o.getOrderCode());
            body.put("status", o.getStatus());
        }
        return ResponseEntity.ok(body);
    }

    /** Tạo đơn nháp khi quét vận đơn (nếu người dùng bật "tự tạo đơn"). */
    @PostMapping("/orders")
    public ResponseEntity<PackingOrderResponse> createDraft(@RequestBody PackingOrderRequest req) {
        Order order = packingService.createDraftFromPacking(req);
        return ResponseEntity.status(HttpStatus.CREATED).body(PackingOrderResponse.from(order));
    }

    /**
     * Nạp đơn để đóng gói: đơn Nháp (tiếp tục sau khi lỡ bấm Back) hoặc đơn đã xác nhận (đơn website...)
     * -> editable=false, trạm chỉ soát + quay video. Không lộ giá vốn.
     */
    @GetMapping("/orders/{orderCode}")
    public ResponseEntity<PackingOrderResponse> getOrder(@PathVariable String orderCode) {
        return ResponseEntity.ok(PackingOrderResponse.from(packingService.loadOrderForPacking(orderCode)));
    }

    /** Soát sản phẩm quét được trên đơn đã xác nhận (kèm serial nếu có). */
    @PostMapping("/orders/{orderCode}/verify")
    public ResponseEntity<PackingOrderResponse> verify(@PathVariable String orderCode, @RequestBody PackingItemRequest req) {
        return ResponseEntity.ok(PackingOrderResponse.from(
                packingService.verifyScan(orderCode, req.getSku(), req.getSerialNumber())));
    }

    /** Gắn mã vận đơn vào đơn đã xác nhận (đơn website chưa có vận đơn). */
    @PutMapping("/orders/{orderCode}/tracking")
    public ResponseEntity<PackingOrderResponse> tracking(@PathVariable String orderCode, @RequestBody Map<String, String> body) {
        return ResponseEntity.ok(PackingOrderResponse.from(
                packingService.attachTracking(orderCode, body.get("trackingCode"))));
    }

    /** Đơn website (hoặc kênh khác) đang chờ đóng gói: chưa có video, chưa giao/huỷ. */
    @GetMapping("/awaiting")
    public ResponseEntity<List<Map<String, Object>>> awaiting(@RequestParam(required = false) String channel) {
        String ch = channel != null && !channel.isBlank() ? channel.trim() : wooProperties.getChannelCode();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Order o : packingService.awaitingPacking(ch)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("orderCode", o.getOrderCode());
            m.put("referenceCode", o.getReferenceCode());
            m.put("status", o.getStatus());
            m.put("customerName", o.getCustomer() != null ? o.getCustomer().getFullName() : null);
            m.put("totalAmount", o.getTotalAmount());
            m.put("codAmount", o.getCodAmount());
            m.put("paymentStatus", o.getPaymentStatus());
            m.put("webAlert", o.getWebAlert());
            m.put("createdAt", o.getCreatedAt());
            m.put("trackingCode", o.getTrackingCode());
            m.put("items", o.getDetails().stream()
                    .map(d -> d.getProductName() + " x" + d.getQuantity()).toList());
            out.add(m);
        }
        return ResponseEntity.ok(out);
    }

    /** Thêm 1 sản phẩm quét được vào đơn. */
    @PostMapping("/orders/{orderCode}/items")
    public ResponseEntity<PackingOrderResponse> addItem(@PathVariable String orderCode,
                                                        @RequestBody PackingItemRequest req) {
        Order order = packingService.addItemBySku(orderCode, req);
        return ResponseEntity.ok(PackingOrderResponse.from(order));
    }

    /** Sửa đơn giá / số lượng 1 dòng sản phẩm. */
    @PutMapping("/orders/{orderCode}/items/{itemId}")
    public ResponseEntity<PackingOrderResponse> updateItem(@PathVariable String orderCode,
                                                           @PathVariable Long itemId,
                                                           @RequestBody Map<String, Object> body) {
        java.math.BigDecimal price = body.get("unitPrice") != null ? new java.math.BigDecimal(body.get("unitPrice").toString()) : null;
        Integer qty = body.get("quantity") != null ? Integer.valueOf(body.get("quantity").toString()) : null;
        return ResponseEntity.ok(PackingOrderResponse.from(packingService.updateItem(orderCode, itemId, price, qty)));
    }

    /** Xoá 1 dòng sản phẩm khỏi đơn. */
    @DeleteMapping("/orders/{orderCode}/items/{itemId}")
    public ResponseEntity<PackingOrderResponse> removeItem(@PathVariable String orderCode, @PathVariable Long itemId) {
        return ResponseEntity.ok(PackingOrderResponse.from(packingService.removeItem(orderCode, itemId)));
    }

    /** Cập nhật thông tin người nhận (OCR / sửa tay). */
    @PutMapping("/orders/{orderCode}/recipient")
    public ResponseEntity<PackingOrderResponse> updateRecipient(@PathVariable String orderCode,
                                                                @RequestBody PackingRecipientRequest req) {
        Order order = packingService.updateRecipient(orderCode, req);
        return ResponseEntity.ok(PackingOrderResponse.from(order));
    }

    /** Gắn đường dẫn video đóng gói (trên máy client) vào đơn. */
    @PostMapping("/orders/{orderCode}/video")
    public ResponseEntity<PackingOrderResponse> attachVideo(@PathVariable String orderCode,
                                                            @RequestBody PackingVideoRequest req) {
        Order order = packingService.attachVideoPath(orderCode, req.getVideoPath());
        return ResponseEntity.ok(PackingOrderResponse.from(order));
    }

    /**
     * Gõ tay tìm sản phẩm theo tên / SKU / barcode (khi SP chưa có barcode hoặc barcode lỗi).
     * Trả về tối đa 15 dòng, KHÔNG lộ giá vốn.
     */
    @GetMapping("/search")
    public ResponseEntity<List<Map<String, Object>>> search(@RequestParam(required = false) String keyword) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProductVariant v : packingService.searchVariants(keyword, 15)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sku", v.getSku());
            m.put("productName", v.getProductName());
            m.put("variantName", v.getVariantName());
            m.put("name", v.getProductName()
                    + (v.getVariantName() != null && !v.getVariantName().isBlank()
                    && !"Mặc định".equalsIgnoreCase(v.getVariantName()) ? " - " + v.getVariantName() : ""));
            m.put("price", v.getPrice() != null ? v.getPrice() : BigDecimal.ZERO);
            m.put("stock", v.getStockQuantity() != null ? v.getStockQuantity() : 0);
            m.put("imageUrl", v.getImageUrl());
            out.add(m);
        }
        return ResponseEntity.ok(out);
    }

    /** Tra cứu nhanh thông tin sản phẩm theo SKU quét được (không lộ giá vốn). */
    @GetMapping("/lookup/{sku}")
    public ResponseEntity<Map<String, Object>> lookup(@PathVariable String sku) {
        ProductVariant v = packingService.lookupBySku(sku);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sku", v.getSku());
        body.put("name", v.getProductName()
                + (v.getVariantName() != null && !v.getVariantName().isBlank() ? " - " + v.getVariantName() : ""));
        body.put("price", v.getPrice() != null ? v.getPrice() : BigDecimal.ZERO);
        body.put("stock", v.getStockQuantity() != null ? v.getStockQuantity() : 0);
        return ResponseEntity.ok(body);
    }
}
