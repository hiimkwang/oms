package com.oms.module.website.service;

import com.oms.config.exception.BusinessException;
import com.oms.module.inventory.entity.Inventory;
import com.oms.module.inventory.repository.InventoryRepository;
import com.oms.module.setting.entity.Branch;
import com.oms.module.setting.entity.SalesChannel;
import com.oms.module.setting.entity.SystemSetting;
import com.oms.module.setting.repository.BranchRepository;
import com.oms.module.setting.repository.SalesChannelRepository;
import com.oms.module.setting.repository.SystemSettingRepository;
import com.oms.module.website.config.WooProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Tiện ích dùng chung cho đồng bộ website: chi nhánh chính, kênh "Website",
 * mốc thời gian đồng bộ (lưu ở bảng system_settings) và số tồn khả dụng đẩy lên web.
 */
@Component
@RequiredArgsConstructor
public class WebSyncSupport {

    public static final String KEY_STOCK_SYNC_AT = "WOO_STOCK_SYNC_AT";
    public static final String KEY_ORDER_PULL_AT = "WOO_ORDER_PULL_AT";
    public static final String KEY_LAST_FULL_SYNC_AT = "WOO_LAST_FULL_SYNC_AT";

    private final WooProperties props;
    private final BranchRepository branchRepository;
    private final SalesChannelRepository salesChannelRepository;
    private final SystemSettingRepository settingRepository;
    private final InventoryRepository inventoryRepository;

    /** Chi nhánh xuất hàng cho website: cấu hình app.woo.branch-id, không có thì chi nhánh đầu tiên đang hoạt động. */
    public Long mainBranchId() {
        Long configured = props.branchIdOrNull();
        if (configured != null) return configured;
        return branchRepository.findAll(Sort.by("id")).stream()
                .filter(Branch::isActive)
                .map(Branch::getId)
                .findFirst()
                .orElseThrow(() -> new BusinessException("Chưa có chi nhánh nào để xuất hàng cho đơn website!"));
    }

    /** Mã kênh "Website"; chưa có trong Cài đặt > Kênh bán hàng thì tạo mới để đơn hiển thị đúng nguồn. */
    @Transactional
    public String ensureChannelCode() {
        String code = props.getChannelCode();
        boolean exists = salesChannelRepository.findAll().stream()
                .anyMatch(c -> c.getCode() != null && c.getCode().equalsIgnoreCase(code));
        if (!exists) {
            SalesChannel c = new SalesChannel();
            c.setCode(code);
            c.setName("Website");
            c.setDescription("Đơn tự đồng bộ từ website mechkey.vn");
            c.setActive(true);
            salesChannelRepository.save(c);
        }
        return code;
    }

    /** Số có thể bán của biến thể tại chi nhánh chính (không âm, không vượt tồn thực tế). */
    public int availableForWeb(Long variantId, Long branchId) {
        Inventory inv = inventoryRepository.findByVariantIdAndBranchId(variantId, branchId).orElse(null);
        if (inv == null) return 0;
        int stock = inv.getStock() != null ? inv.getStock() : 0;
        int avail = inv.getAvailableStock() != null ? inv.getAvailableStock() : stock;
        return Math.max(0, Math.min(stock, avail));
    }

    public String getSetting(String key) {
        return settingRepository.findById(key).map(SystemSetting::getSettingValue).orElse(null);
    }

    @Transactional
    public void putSetting(String key, String value, String description) {
        SystemSetting s = settingRepository.findById(key).orElseGet(() -> {
            SystemSetting n = new SystemSetting();
            n.setSettingKey(key);
            return n;
        });
        s.setSettingValue(value);
        s.setDescription(description);
        settingRepository.save(s);
    }

    /** Chuẩn hoá chữ để so khớp: bỏ dấu, đ->d, thường hoá, bỏ ký tự đặc biệt, giải mã vài thực thể HTML hay gặp. */
    public static String normalize(String s) {
        if (s == null) return "";
        String r = s.replace("&#8211;", " ").replace("&#8212;", " ").replace("&amp;", "&")
                .replace("&#038;", "&").replace("&quot;", " ").replace("&#8217;", "'");
        r = r.replace('đ', 'd').replace('Đ', 'D');
        r = Normalizer.normalize(r, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        r = r.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        return r.replaceAll("\\s+", " ");
    }
}
