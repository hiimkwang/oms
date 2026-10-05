package com.oms.module.tool.service;

import com.oms.module.tool.entity.ToolConfig;
import com.oms.module.tool.repository.ToolConfigRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class ToolConfigService {

    /** Chỉ cho phép khoá dạng chữ/số/gạch để không ai nhét khoá lạ vào bảng. */
    private static final Pattern KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,100}$");

    private final ToolConfigRepository repository;

    @Transactional(readOnly = true)
    public Optional<ToolConfig> get(String key) {
        validateKey(key);
        return repository.findById(key);
    }

    @Transactional
    public ToolConfig save(String key, String json, String username) {
        validateKey(key);
        ToolConfig cfg = repository.findById(key).orElse(ToolConfig.builder().configKey(key).build());
        cfg.setConfigValue(json);
        cfg.setUpdatedBy(username);
        cfg.setUpdatedAt(LocalDateTime.now());
        return repository.save(cfg);
    }

    @Transactional
    public void delete(String key) {
        validateKey(key);
        repository.deleteById(key);
    }

    private void validateKey(String key) {
        if (key == null || !KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("Khoá cấu hình không hợp lệ: " + key);
        }
    }
}
