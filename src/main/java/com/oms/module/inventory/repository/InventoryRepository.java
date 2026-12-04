package com.oms.module.inventory.repository;

import com.oms.module.inventory.entity.Inventory;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface InventoryRepository extends JpaRepository<Inventory, Long> {

    // 1. Tìm chính xác số tồn kho của 1 sản phẩm tại 1 chi nhánh cụ thể (Dùng khi Tạo đơn/Trừ kho)
    Optional<Inventory> findByVariantIdAndBranchId(Long variantId, Long branchId);

    // 1b. Phiên bản KHÓA GHI (PESSIMISTIC_WRITE): dùng trong các giao dịch trừ/cộng kho
    // để tuần tự hóa cập nhật tồn kho -> chống bán âm (oversell) và nhập đôi do race condition.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM Inventory i WHERE i.variantId = :variantId AND i.branchId = :branchId")
    Optional<Inventory> findByVariantIdAndBranchIdForUpdate(@Param("variantId") Long variantId, @Param("branchId") Long branchId);

    // 1c. Đồng bộ website: các biến thể có tồn kho thay đổi tại chi nhánh kể từ mốc thời gian
    @Query("SELECT DISTINCT i.variantId FROM Inventory i WHERE i.branchId = :branchId AND i.updatedAt > :since")
    List<Long> findVariantIdsChangedSince(@Param("branchId") Long branchId, @Param("since") LocalDateTime since);

    // 2. Xem 1 sản phẩm đang nằm rải rác ở những chi nhánh nào (Dùng cho Modal Kiểm tra tồn kho)
    List<Inventory> findByVariantId(Long variantId);

    // 3. Xem toàn bộ tồn kho của 1 chi nhánh (Dùng cho Báo cáo Chi nhánh)
    List<Inventory> findByBranchId(Long branchId);

    @Query("SELECT i, v, p FROM Inventory i " +
            "JOIN ProductVariant v ON i.variantId = v.id " +
            "JOIN Product p ON v.product.id = p.id " +
            "WHERE (:branchId IS NULL OR i.branchId = :branchId) " +
            "AND (:keyword IS NULL OR :keyword = '' OR LOWER(p.name) LIKE LOWER(CONCAT('%', :keyword, '%')) OR LOWER(v.sku) LIKE LOWER(CONCAT('%', :keyword, '%'))) " +
            "AND (:minStock IS NULL OR i.stock >= :minStock) " +
            "AND (:maxStock IS NULL OR i.stock <= :maxStock) " +
            "AND (:startDate IS NULL OR p.createdAt >= :startDate) " +
            "AND (:endDate IS NULL OR p.createdAt <= :endDate) " +
            "ORDER BY p.createdAt DESC")
    List<Object[]> filterInventory(
            @Param("branchId") Long branchId,
            @Param("keyword") String keyword,
            @Param("minStock") Integer minStock,
            @Param("maxStock") Integer maxStock,
            @Param("startDate") LocalDateTime startDate,
            @Param("endDate") LocalDateTime endDate
    );

    // Lấy số tồn kho vật lý dựa vào mã SKU và Chi nhánh
    @Query("SELECT i.stock FROM Inventory i, ProductVariant v WHERE i.variantId = v.id AND i.branchId = :branchId AND v.sku = :sku")
    Integer getStockByBranchAndSku(@Param("branchId") Long branchId, @Param("sku") String sku);

    // Tính tổng giá trị tồn kho toàn hệ thống
    @Query("SELECT COALESCE(SUM(i.stock * v.costPrice), 0) FROM Inventory i JOIN ProductVariant v ON i.variantId = v.id")
    BigDecimal sumTotalInventoryValue();

    @Query("SELECT SUM(i.stock) FROM Inventory i JOIN ProductVariant v ON i.variantId = v.id WHERE v.sku = :sku")
    Integer getTotalStockBySku(@Param("sku") String sku);

    // BÁO CÁO BÁN CHẠY / TỒN ĐỌNG: tất cả biến thể đã từng nhập kho kèm tổng tồn & giá vốn
    @Query("SELECT v.sku, p.name, v.variantName, COALESCE(SUM(i.stock), 0), v.costPrice, v.imageUrl " +
            "FROM Inventory i JOIN ProductVariant v ON i.variantId = v.id JOIN v.product p " +
            "GROUP BY v.id, v.sku, p.name, v.variantName, v.costPrice, v.imageUrl")
    List<Object[]> findAllStockedVariants();

    // CẢNH BÁO TỒN KHO THẤP: các biến thể (đã từng nhập kho) có tổng tồn <= ngưỡng
    @Query("SELECT v.sku, p.name, v.variantName, COALESCE(SUM(i.stock), 0) AS total, v.imageUrl " +
            "FROM Inventory i JOIN ProductVariant v ON i.variantId = v.id JOIN v.product p " +
            "GROUP BY v.id, v.sku, p.name, v.variantName, v.imageUrl " +
            "HAVING COALESCE(SUM(i.stock), 0) <= :threshold " +
            "ORDER BY total ASC")
    List<Object[]> findLowStockItems(@Param("threshold") int threshold);
}