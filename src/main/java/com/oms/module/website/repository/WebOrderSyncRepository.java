package com.oms.module.website.repository;

import com.oms.module.website.entity.WebOrderSync;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface WebOrderSyncRepository extends JpaRepository<WebOrderSync, Long> {

    Optional<WebOrderSync> findByOrderCode(String orderCode);

    List<WebOrderSync> findTop20ByOrderBySyncedAtDesc();

    List<WebOrderSync> findTop20ByLastErrorIsNotNullOrderBySyncedAtDesc();

    /** Đơn cần thử lại: lần trước lỗi (dataHash bị xoá) và chưa quá số lần thử; cũ nhất trước để không bỏ đói đơn khác. */
    @Query("select s from WebOrderSync s where s.dataHash is null and s.lastError is not null"
            + " and coalesce(s.attempts, 0) < :max order by s.syncedAt asc")
    List<WebOrderSync> findRetryable(@Param("max") int max, Pageable page);
}
