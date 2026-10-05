package com.oms.module.tool.controller;

import com.oms.module.tool.entity.ToolConfig;
import com.oms.module.tool.service.ToolConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Lưu/đọc cấu hình công cụ dạng JSON (VD khoá SELLING_PRICING_FEES cho trang Phân tích giá & Lãi sàn).
 * GET trả thẳng chuỗi JSON đã lưu; 204 nếu chưa có.
 */
@RestController
@RequestMapping("/api/v1/tools/config")
@RequiredArgsConstructor
public class ToolConfigApiController {

    private final ToolConfigService toolConfigService;

    private String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null ? auth.getName() : "anonymous";
    }

    @GetMapping(value = "/{key}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> get(@PathVariable String key) {
        try {
            return toolConfigService.get(key)
                    .map(c -> ResponseEntity.ok(c.getConfigValue()))
                    .orElse(ResponseEntity.noContent().build());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body("{\"message\":\"" + e.getMessage() + "\"}");
        }
    }

    @PutMapping(value = "/{key}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> save(@PathVariable String key, @RequestBody String json) {
        try {
            if (json == null || json.isBlank() || json.length() > 200_000) {
                return ResponseEntity.badRequest().body(Map.of("message", "Dữ liệu cấu hình rỗng hoặc quá lớn!"));
            }
            ToolConfig saved = toolConfigService.save(key, json, currentUsername());
            return ResponseEntity.ok(Map.of("status", "success", "updatedAt", String.valueOf(saved.getUpdatedAt())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    @DeleteMapping("/{key}")
    public ResponseEntity<?> delete(@PathVariable String key) {
        try {
            toolConfigService.delete(key);
            return ResponseEntity.ok(Map.of("status", "success"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }
}
