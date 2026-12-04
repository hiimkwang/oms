package com.oms.module.website.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Nhật ký đồng bộ 1 đơn website -> OMS. Khoá chính = ID đơn WooCommerce
 * nên 1 đơn web không bao giờ sinh 2 đơn OMS (kể cả khi webhook và lịch quét chạy trùng nhau).
 */
@Entity
@Table(name = "web_order_syncs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WebOrderSync {

    @Id
    @Column(name = "woo_order_id")
    private Long wooOrderId;

    /** Số đơn hiển thị trên web (thường trùng ID). */
    @Column(name = "woo_number", length = 50)
    private String wooNumber;

    /** Mã đơn OMS tương ứng (null = chưa tạo, vd đơn còn chờ thanh toán). */
    @Column(name = "order_code", length = 100)
    private String orderCode;

    @Column(name = "woo_status", length = 50)
    private String wooStatus;

    /** Dấu vân tay nội dung đã đồng bộ, để bỏ qua khi web gửi lại đúng dữ liệu cũ. */
    @Column(name = "data_hash", length = 64)
    private String dataHash;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "synced_at")
    private LocalDateTime syncedAt;

    /** Số lần đồng bộ lỗi liên tiếp: thử lại tối đa WebOrderSyncService.MAX_ATTEMPTS lần rồi dừng và báo chuông. */
    @Column(name = "attempts")
    private Integer attempts;
}
