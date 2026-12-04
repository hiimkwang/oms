package com.oms.module.website.entity;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Cặp ghép 1 biến thể OMS <-> 1 sản phẩm/phân loại trên website.
 * Sản phẩm đơn (simple) trên web: wooVariationId = 0.
 */
@Entity
@Table(name = "web_product_links", uniqueConstraints = {
        @UniqueConstraint(name = "uk_web_link_variant", columnNames = {"variant_id"}),
        @UniqueConstraint(name = "uk_web_link_woo", columnNames = {"woo_product_id", "woo_variation_id"})
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WebProductLink {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "variant_id", nullable = false)
    private Long variantId;

    /** SKU biến thể OMS tại lúc ghép (để hiển thị; đối chiếu chính vẫn theo variantId). */
    @Column(name = "sku", length = 100)
    private String sku;

    @Column(name = "woo_product_id", nullable = false)
    private Long wooProductId;

    @Column(name = "woo_variation_id", nullable = false)
    @Builder.Default
    private Long wooVariationId = 0L;

    /** Tên sản phẩm + phân loại trên web (để hiển thị). */
    @Column(name = "woo_name", length = 500)
    private String wooName;

    /** Số tồn đã đẩy lên web lần gần nhất (null = chưa đẩy). */
    @Column(name = "last_pushed_stock")
    private Integer lastPushedStock;

    @Column(name = "last_pushed_at")
    private LocalDateTime lastPushedAt;

    /** OMS đã tự điền SKU lên web (web trước đó để trống) -> bỏ ghép / ghép lại thì xoá SKU đó trên web. */
    @Column(name = "sku_written")
    private Boolean skuWritten;

    /** Giá bán đã đẩy lên web lần gần nhất (null = chưa đẩy giá). */
    @Column(name = "last_pushed_price", precision = 15, scale = 2)
    private java.math.BigDecimal lastPushedPrice;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private LocalDateTime createdAt;

    public boolean isVariation() {
        return wooVariationId != null && wooVariationId > 0;
    }
}
