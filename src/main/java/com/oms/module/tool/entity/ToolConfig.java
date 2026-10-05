package com.oms.module.tool.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Cấu hình dùng chung cho các công cụ (VD: bảng phí Shopee ở trang Phân tích giá & Lãi sàn).
 * Lưu nguyên chuỗi JSON để frontend tự quản lý cấu trúc; dùng chung cho mọi tài khoản
 * vì phí sàn là cấu hình của SHOP, không phải của từng người dùng.
 */
@Entity
@Table(name = "tool_configs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ToolConfig {

    @Id
    @Column(name = "config_key", length = 100)
    private String configKey;

    @Column(name = "config_value", columnDefinition = "LONGTEXT")
    private String configValue;

    @Column(name = "updated_by")
    private String updatedBy;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
