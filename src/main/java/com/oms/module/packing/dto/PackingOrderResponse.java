package com.oms.module.packing.dto;

import com.oms.module.order.entity.Order;
import com.oms.module.order.entity.OrderDetail;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Phản hồi an toàn cho trạm đóng gói: KHÔNG lộ giá vốn (costPrice).
 */
@Data
@Builder
public class PackingOrderResponse {
    private String orderCode;
    private String trackingCode;
    private String status;
    private String customerName;
    private String shippingAddress;
    private String note;
    private BigDecimal totalAmount;
    private String packingVideoPath;
    /** true = đơn Nháp (thêm/sửa/xoá sản phẩm được); false = đơn đã xác nhận, trạm chỉ soát + quay video. */
    private boolean editable;
    private String salesChannelCode;
    private String referenceCode;
    private BigDecimal codAmount;
    /** PAID / UNPAID...: trạm hiện "CHƯA THANH TOÁN" cho đơn chuyển khoản chưa nhận tiền (COD = 0). */
    private String paymentStatus;
    /** Cảnh báo từ website (VD web đã huỷ/hoàn tiền) -> trạm hiện đỏ, hỏi lại trước khi Hoàn tất. */
    private String webAlert;
    private String webAlertDetail;
    private List<Item> items;

    @Data
    @Builder
    public static class Item {
        private Long id;
        private String sku;
        private String productName;
        private Integer quantity;
        private BigDecimal unitPrice;
        private String serialNumber;
        /** Dòng tự do (phí, sản phẩm web chưa ghép): không có mã hàng OMS nên không quét/soát được. */
        private boolean custom;
    }

    public static PackingOrderResponse from(Order order) {
        List<Item> items = new ArrayList<>();
        if (order.getDetails() != null) {
            for (OrderDetail d : order.getDetails()) {
                items.add(Item.builder()
                        .id(d.getId())
                        .sku(d.getSku())
                        .productName(d.getProductName())
                        .quantity(d.getQuantity())
                        .unitPrice(d.getUnitPrice())
                        .serialNumber(d.getSerialNumber())
                        .custom(Boolean.TRUE.equals(d.getIsCustom()))
                        .build());
            }
        }
        return PackingOrderResponse.builder()
                .orderCode(order.getOrderCode())
                .trackingCode(order.getTrackingCode())
                .status(order.getStatus())
                .customerName(order.getCustomer() != null ? order.getCustomer().getFullName() : null)
                .shippingAddress(order.getShippingAddress())
                .note(order.getNote())
                .totalAmount(order.getTotalAmount())
                .packingVideoPath(order.getPackingVideoPath())
                .editable("DRAFT".equals(order.getStatus()) && !com.oms.module.packing.service.PackingService.isWebOrder(order))
                .paymentStatus(order.getPaymentStatus())
                .webAlert(order.getWebAlert())
                .webAlertDetail(order.getWebAlertDetail())
                .salesChannelCode(order.getSalesChannelCode())
                .referenceCode(order.getReferenceCode())
                .codAmount(order.getCodAmount())
                .items(items)
                .build();
    }
}
