package com.oms.module.receipt.repository;

import com.oms.module.receipt.entity.Receipt;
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
public interface ReceiptRepository extends JpaRepository<Receipt, Long> {
    Optional<Receipt> findByCode(String code);

    // Khóa ghi dòng phiếu nhập: đảm bảo xác nhận nhập kho (confirmImport) chỉ chạy 1 lần (idempotent)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Receipt r WHERE r.id = :id")
    Optional<Receipt> findByIdForUpdate(@Param("id") Long id);

    boolean existsByCode(String code);

    List<Receipt> findBySupplierCodeAndCreatedAtBetweenOrderByCreatedAtDesc(String code, LocalDateTime start, LocalDateTime end);

    List<Receipt> findBySupplierCodeOrderByCreatedAtDesc(String code);

    @Query("SELECT SUM(r.totalAmount - r.amountPaid) FROM Receipt r " + "WHERE r.supplier.code = :code AND r.status != 'CANCELLED'")
    BigDecimal getTotalDebtAllTime(@Param("code") String code);

    @Query("SELECT COUNT(r), SUM(r.totalAmount) FROM Receipt r " + "WHERE r.supplier.code = :code AND r.createdAt BETWEEN :start AND :end " + "AND r.status != 'CANCELLED'")
    Object[] getBasicStats(@Param("code") String code, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    @Query("SELECT SUM(r.totalAmount - COALESCE(r.amountPaid, 0)) FROM Receipt r " + "WHERE r.supplier.code = :code " + "AND r.paymentStatus IN ('UNPAID', 'PARTIAL') " + "AND r.status != 'CANCELLED' " + "AND r.createdAt BETWEEN :start AND :end")
    BigDecimal getTotalDebt(@Param("code") String code, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end);

    // CÔNG NỢ PHẢI TRẢ NCC: tổng (tiền nhập - đã trả) toàn bộ phiếu nhập còn hiệu lực
    @Query("SELECT COALESCE(SUM(r.totalAmount - COALESCE(r.amountPaid, 0)), 0) FROM Receipt r WHERE r.status != 'CANCELLED'")
    BigDecimal sumSupplierPayables();

    // TRẢ TRƯỚC NCC (hàng đang về): tiền ĐÃ TRẢ cho phiếu nhập CHƯA vào kho.
    // Tiền đã ra khỏi quỹ nhưng hàng chưa được tính vào giá trị tồn kho, nên nếu không cộng
    // khoản này thì "Vốn thực" bị hụt đúng bằng số đã trả trước (bất đối xứng với phần còn nợ,
    // vốn đã được tính vào công nợ phải trả).
    @Query("SELECT COALESCE(SUM(COALESCE(r.amountPaid, 0)), 0) FROM Receipt r " +
            "WHERE r.status != 'CANCELLED' AND (r.importStatus IS NULL OR r.importStatus <> 'COMPLETED')")
    BigDecimal sumSupplierPrepaid();
}