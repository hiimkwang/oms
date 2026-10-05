package com.oms.module.customer.repository;

import com.oms.module.customer.entity.Customer;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CustomerRepository extends JpaRepository<Customer, Long> {
    boolean existsByPhone(String phone);

    Optional<Customer> findByCode(String code);

    // Tìm khách theo SĐT / tài khoản sàn: bỏ qua khoảng trắng 2 đầu và hoa-thường
    // (dữ liệu cũ có " demon00286", "Hieu_22"...). Trả theo id tăng dần -> phần tử đầu là khách gốc.
    @Query("SELECT c FROM Customer c WHERE c.phone IS NOT NULL AND LOWER(TRIM(c.phone)) = :key ORDER BY c.id ASC")
    List<Customer> findAllByPhoneKey(@Param("key") String key);

    // Lọc theo keyword (mã, tên, SĐT)
    @Query("SELECT c FROM Customer c WHERE :keyword IS NULL OR :keyword = '' " +
            "OR LOWER(c.code) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR LOWER(c.fullName) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR c.phone LIKE CONCAT('%', :keyword, '%') ORDER BY c.createdAt DESC")
    List<Customer> searchByKeyword(@Param("keyword") String keyword);

    // Danh sách khách có phân trang + lọc phía BACKEND (keyword + nhóm khách)
    @Query("SELECT c FROM Customer c WHERE (:keyword IS NULL OR :keyword = '' " +
            "OR LOWER(c.code) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR LOWER(c.fullName) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
            "OR c.phone LIKE CONCAT('%', :keyword, '%')) " +
            "AND (:group IS NULL OR :group = '' OR c.customerGroup = :group)")
    Page<Customer> searchPage(@Param("keyword") String keyword, @Param("group") String group, Pageable pageable);

    @Modifying
    @Query("DELETE FROM Customer c WHERE c.code IN :codes")
    void deleteAllByCodeIn(@Param("codes") List<String> codes);

    // Khi đổi tên nhóm: cập nhật lại tên nhóm cho tất cả khách hàng đang thuộc nhóm cũ
    @Modifying
    @Query("UPDATE Customer c SET c.customerGroup = :newName WHERE c.customerGroup = :oldName")
    int renameCustomerGroup(@Param("oldName") String oldName, @Param("newName") String newName);

    long countByCustomerGroup(String customerGroup);

    List<Customer> findByFullNameContainingIgnoreCaseOrPhoneContaining(String fullName, String phone);
}
