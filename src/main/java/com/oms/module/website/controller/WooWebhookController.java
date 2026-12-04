package com.oms.module.website.controller;

import com.oms.module.website.config.WooProperties;
import com.oms.module.website.service.WebOrderSyncService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Nhận webhook "Đơn hàng được tạo / cập nhật" từ WooCommerce.
 * Không cần đăng nhập (máy chủ web gọi vào) nên BẮT BUỘC kiểm chữ ký HMAC-SHA256 bằng khoá bí mật
 * (app.woo.webhook-secret, điền giống ô "Secret" khi tạo webhook). Sai chữ ký -> 401.
 * Trả lời ngay (WooCommerce tự tắt webhook nếu bị chậm/lỗi nhiều lần), việc đồng bộ chạy nền:
 * đọc lại đơn mới nhất qua API rồi mới xử lý, nên webhook đến trễ/lộn thứ tự cũng không sai.
 */
@RestController
@RequestMapping("/api/v1/webhooks/woo")
@RequiredArgsConstructor
@Slf4j
public class WooWebhookController {

    private final WooProperties props;
    private final WebOrderSyncService orderSyncService;
    private final ObjectMapper objectMapper;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "woo-webhook");
        t.setDaemon(true);
        return t;
    });

    @PostMapping
    public ResponseEntity<String> receive(@RequestBody(required = false) byte[] body,
                                          @RequestHeader(value = "X-WC-Webhook-Topic", required = false) String topic,
                                          @RequestHeader(value = "X-WC-Webhook-Signature", required = false) String signature) {
        byte[] raw = body != null ? body : new byte[0];
        // Lần tạo webhook, WooCommerce gửi "ping" (webhook_id=..., không có topic) -> chỉ cần trả 200
        if (topic == null || topic.isBlank()) return ResponseEntity.ok("pong");
        if (!props.isEnabled()) return ResponseEntity.ok("disabled");
        if (!validSignature(raw, signature)) {
            log.warn("Webhook website sai chữ ký (topic {}), bỏ qua", topic);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        if (!topic.startsWith("order.") || topic.equals("order.deleted")) return ResponseEntity.ok("ignored");
        long id;
        try {
            JsonNode n = objectMapper.readTree(raw);
            id = n.path("id").asLong(0);
        } catch (Exception e) {
            return ResponseEntity.ok("unreadable");
        }
        if (id <= 0) return ResponseEntity.ok("no id");
        worker.submit(() -> {
            try {
                orderSyncService.syncById(id, false);
            } catch (Exception e) {
                log.warn("Webhook đơn web #{} lỗi: {} (lịch quét 2 phút sẽ thử lại)", id, e.getMessage());
            }
        });
        return ResponseEntity.ok("queued");
    }

    private boolean validSignature(byte[] raw, String signature) {
        String secret = props.getWebhookSecret();
        if (secret == null || secret.isBlank() || signature == null || signature.isBlank()) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = Base64.getEncoder().encodeToString(mac.doFinal(raw));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    signature.trim().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    @PreDestroy
    void shutdown() {
        worker.shutdown();
    }
}
