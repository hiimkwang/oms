package com.oms.module.packing.service;

import com.oms.constant.CommonConstants.OrderStatusConstant;
import com.oms.constant.CommonConstants.PaymentStatusConstant;
import com.oms.module.customer.entity.Customer;
import com.oms.module.customer.repository.CustomerRepository;
import com.oms.module.customer.service.CustomerService;
import com.oms.module.order.entity.Order;
import com.oms.module.order.entity.OrderActivity;
import com.oms.module.order.entity.OrderDetail;
import com.oms.module.order.repository.OrderRepository;
import com.oms.module.packing.dto.PackingItemRequest;
import com.oms.module.packing.dto.PackingOrderRequest;
import com.oms.module.packing.dto.PackingRecipientRequest;
import com.oms.module.product.entity.Product;
import com.oms.module.product.entity.ProductVariant;
import com.oms.module.product.repository.ProductVariantRepository;
import com.oms.utility.TextUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.UUID;

/**
 * Nghiệp vụ trạm đóng gói: tạo đơn NHÁP tự động + thêm sản phẩm theo SKU quét được.
 * Đơn luôn ở trạng thái DRAFT (không trừ kho) để nhân viên soát lại trước khi xác nhận.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PackingService {

    public static final String WALK_IN_CODE = "KHACHLE";
    /** Ghi chú đánh dấu khách do trạm đóng gói tự tạo (để biết có thể xoá khi gộp vào khách trùng SĐT). */
    public static final String AUTO_NOTE = "Khách tạo tự động từ trạm đóng gói";

    private final OrderRepository orderRepository;
    private final CustomerRepository customerRepository;
    private final CustomerService customerService;
    private final ProductVariantRepository variantRepository;

    /** Lấy (hoặc tạo nếu chưa có) khách "Khách lẻ" mặc định để gắn cho đơn đóng gói. */
    @Transactional
    public Customer getOrCreateWalkInCustomer() {
        return customerRepository.findByCode(WALK_IN_CODE).orElseGet(() -> {
            Customer c = new Customer();
            c.setCode(WALK_IN_CODE);
            c.setFullName("Khách lẻ");
            c.setCustomerGroup("Khách lẻ");
            c.setNote("Khách mặc định cho đơn tạo từ trạm đóng gói");
            return customerRepository.save(c);
        });
    }

    /** Tìm đơn hiện có theo mã vận đơn (để cảnh báo trùng, không tự tạo lại). */
    public Order findByTracking(String trackingCode) {
        String t = emptyToNull(trackingCode);
        if (t == null) return null;
        return orderRepository.findFirstByTrackingCodeOrderByCreatedAtDesc(t).orElse(null);
    }

    /** Tạo đơn nháp mới từ vận đơn quét được. */
    @Transactional
    public Order createDraftFromPacking(PackingOrderRequest req) {
        // Có SĐT -> dồn về khách đã có cùng SĐT; chưa có -> tạo khách riêng KH{timestamp}
        // (không dùng chung 1 khách "KHACHLE"). Thông tin người nhận (nếu có) điền luôn.
        String address = TextUtil.normalizeAddress(req.getShippingAddress());
        Customer customer = customerService.findOrCreateForOrder(
                req.getRecipientName(), req.getRecipientPhone(), address, AUTO_NOTE);

        String code = "DH" + System.currentTimeMillis() + "-"
                + UUID.randomUUID().toString().substring(0, 4).toUpperCase();

        Order order = Order.builder()
                .orderCode(code)
                .customer(customer)
                .status(OrderStatusConstant.DRAFT)
                .paymentStatus(PaymentStatusConstant.UNPAID)
                .trackingCode(emptyToNull(req.getTrackingCode()))
                .referenceCode(emptyToNull(req.getReferenceCode()))
                .salesChannelCode(emptyToNull(req.getSalesChannelCode()))
                .branchId(req.getBranchId())
                .shippingAddress(composeRecipient(req.getRecipientName(), req.getRecipientPhone(), address))
                .note(emptyToNull(req.getNote()))
                .totalAmount(BigDecimal.ZERO)
                .discountAmount(BigDecimal.ZERO)
                .shippingFee(BigDecimal.ZERO)
                .codAmount(BigDecimal.ZERO)
                .amountPaid(BigDecimal.ZERO)
                .details(new ArrayList<>())
                .createdAt(LocalDateTime.now())
                .build();

        addActivity(order, "Tạo từ đóng gói",
                "Đơn nháp được tạo tự động tại trạm đóng gói" +
                        (req.getTrackingCode() != null ? " (vận đơn " + req.getTrackingCode() + ")" : ""));

        return orderRepository.save(order);
    }

    /** Thêm 1 sản phẩm (theo SKU quét được) vào đơn nháp. Trùng SKU + chưa có serial -> cộng dồn số lượng. */
    @Transactional
    public Order addItemBySku(String orderCode, PackingItemRequest req) {
        Order order = getEditableOrder(orderCode);
        String scanned = req.getSku() != null ? req.getSku().trim() : "";
        if (scanned.isEmpty()) {
            throw new RuntimeException("Thiếu mã sản phẩm!");
        }
        int qty = (req.getQuantity() != null && req.getQuantity() > 0) ? req.getQuantity() : 1;
        String serial = emptyToNull(req.getSerialNumber());

        ProductVariant variant = resolveVariant(scanned);
        String sku = variant.getSku(); // luôn lưu SKU chuẩn của biến thể (dù quét bằng barcode)
        Product product = variant.getProduct();
        String varName = variant.getVariantName();
        String productName = (product != null ? product.getName() : "Sản phẩm")
                + (varName != null && !varName.trim().isEmpty() ? " - " + varName : "");
        BigDecimal unitPrice = variant.getPrice() != null ? variant.getPrice() : BigDecimal.ZERO;
        BigDecimal costPrice = variant.getCostPrice() != null ? variant.getCostPrice() : BigDecimal.ZERO;

        // Gộp dòng nếu cùng SKU và (cả hai đều không serial) -> tránh đẻ quá nhiều dòng khi quét lố
        OrderDetail merge = null;
        if (serial == null) {
            for (OrderDetail d : order.getDetails()) {
                if (sku.equals(d.getSku()) && d.getSerialNumber() == null
                        && (d.getIsCustom() == null || !d.getIsCustom())) {
                    merge = d;
                    break;
                }
            }
        }

        if (merge != null) {
            merge.setQuantity(merge.getQuantity() + qty);
            merge.setTotalPrice(merge.getUnitPrice().multiply(BigDecimal.valueOf(merge.getQuantity())));
        } else {
            OrderDetail detail = OrderDetail.builder()
                    .order(order)
                    .product(product)
                    .sku(sku)
                    .productName(productName)
                    .quantity(qty)
                    .unitPrice(unitPrice)
                    .costPrice(costPrice)
                    .totalPrice(unitPrice.multiply(BigDecimal.valueOf(qty)))
                    .isCustom(false)
                    .serialNumber(serial)
                    .warrantyMonths(parseWarrantyMonths(product))
                    .build();
            order.getDetails().add(detail);
        }

        recalcTotal(order);
        return orderRepository.save(order);
    }

    /** Cập nhật đơn giá / số lượng của 1 dòng sản phẩm (nhập tay tại trạm đóng gói). */
    @Transactional
    public Order updateItem(String orderCode, Long itemId, BigDecimal unitPrice, Integer quantity) {
        Order order = getEditableOrder(orderCode);
        OrderDetail d = order.getDetails().stream().filter(x -> itemId.equals(x.getId())).findFirst()
                .orElseThrow(() -> new RuntimeException("Không tìm thấy dòng sản phẩm!"));
        if (unitPrice != null) {
            if (unitPrice.signum() < 0) throw new RuntimeException("Đơn giá không được âm!");
            d.setUnitPrice(unitPrice);
        }
        if (quantity != null && quantity > 0) d.setQuantity(quantity);
        d.setTotalPrice(d.getUnitPrice().multiply(BigDecimal.valueOf(d.getQuantity())));
        recalcTotal(order);
        return orderRepository.save(order);
    }

    /** Xoá 1 dòng sản phẩm khỏi đơn (quét nhầm). */
    @Transactional
    public Order removeItem(String orderCode, Long itemId) {
        Order order = getEditableOrder(orderCode);
        order.getDetails().removeIf(x -> itemId.equals(x.getId()));
        recalcTotal(order);
        return orderRepository.save(order);
    }

    /** Suy ra số tháng bảo hành từ chuỗi warrantyPeriod của sản phẩm (VD "12 tháng", "1 năm"). Dùng chung cho đơn website. */
    public static Integer parseWarrantyMonths(Product p) {
        if (p == null || p.getWarrantyPeriod() == null) return null;
        String w = p.getWarrantyPeriod().toLowerCase();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)").matcher(w);
        if (!m.find()) return null;
        int n = Integer.parseInt(m.group(1));
        if ((w.contains("năm") || w.contains("nam") || w.contains("year")) && !w.contains("tháng") && !w.contains("thang")) n *= 12;
        return n > 0 ? n : null;
    }

    /** Cập nhật thông tin người nhận (tên/SĐT/địa chỉ) sau khi OCR hoặc sửa tay. */
    @Transactional
    public Order updateRecipient(String orderCode, PackingRecipientRequest req) {
        Order order = getEditableOrder(orderCode);
        String rName = emptyToNull(req.getRecipientName());
        String rPhone = TextUtil.normalizePhone(req.getRecipientPhone());
        String rAddr = TextUtil.normalizeAddress(req.getShippingAddress());

        Customer c = order.getCustomer();
        // 1) Nhập SĐT trùng với khách ĐÃ CÓ (khác khách đang gắn) -> chuyển đơn sang khách đó,
        //    không để 2 hồ sơ cùng SĐT. Khách tạm do trạm đóng gói tạo và không còn đơn khác thì xoá.
        if (rPhone != null) {
            Customer existing = customerService.findByPhone(rPhone).orElse(null);
            if (existing != null && (c == null || !existing.getId().equals(c.getId()))) {
                customerService.fillBlanks(existing, rName, rPhone, rAddr);
                customerRepository.save(existing);
                order.setCustomer(existing);
                Customer old = c;
                c = existing;
                if (old != null && !WALK_IN_CODE.equals(old.getCode()) && AUTO_NOTE.equals(old.getNote())) {
                    orderRepository.saveAndFlush(order); // ghi customer_id mới xuống DB trước khi đếm
                    if (orderRepository.countByCustomer_Id(old.getId()) == 0) {
                        customerRepository.delete(old);  // khách tạm không còn đơn nào -> dọn luôn
                    }
                }
            }
        }
        // 2) Đồng bộ thông tin người nhận vào khách của đơn (bỏ qua khách chung KHACHLE cũ nếu có)
        if (c != null && !WALK_IN_CODE.equals(c.getCode())) {
            // Khách do trạm đóng gói tự tạo -> ghi đè thoải mái; khách quản lý tay -> chỉ điền chỗ còn trống
            boolean autoCustomer = AUTO_NOTE.equals(c.getNote());
            boolean blankName = c.getFullName() == null || c.getFullName().isBlank()
                    || "Khách lẻ".equalsIgnoreCase(c.getFullName().trim());
            if (rName != null && (autoCustomer || blankName)) c.setFullName(rName);
            // Cùng SĐT (chỉ khác hoa-thường/khoảng trắng) thì giữ nguyên SĐT đang có
            if (rPhone != null && !TextUtil.phoneKey(rPhone).equals(TextUtil.phoneKey(c.getPhone()))) c.setPhone(rPhone);
            if (rAddr != null && (autoCustomer || c.getShipAddressDetail() == null || c.getShipAddressDetail().isBlank())) {
                c.setShipAddressDetail(rAddr);
            }
            customerRepository.save(c);
        }
        // Cập nhật mã đơn sàn / nguồn đơn / chi nhánh nếu người dùng nhập/sửa ở trạm đóng gói
        if (emptyToNull(req.getReferenceCode()) != null) order.setReferenceCode(req.getReferenceCode().trim());
        if (emptyToNull(req.getSalesChannelCode()) != null) order.setSalesChannelCode(req.getSalesChannelCode().trim());
        if (req.getBranchId() != null) order.setBranchId(req.getBranchId());
        order.setShippingAddress(composeRecipient(rName, rPhone, rAddr));
        if (req.getNote() != null) order.setNote(emptyToNull(req.getNote()));
        order.getDetails().size(); // nạp details trong transaction để tránh LazyInitializationException khi build response
        return orderRepository.save(order);
    }

    /** Gắn đường dẫn video (trên máy client) vào đơn. */
    @Transactional
    public Order attachVideoPath(String orderCode, String videoPath) {
        Order order = orderRepository.findByOrderCode(orderCode)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy đơn hàng: " + orderCode));
        order.setPackingVideoPath(emptyToNull(videoPath));
        addActivity(order, "Video đóng gói", describeVideo(videoPath));
        order.getDetails().size(); // nạp details trong transaction để tránh LazyInitializationException khi build response
        Order saved = orderRepository.save(order);
        return saved;
    }

    /** Mô tả thân thiện cho lịch sử thao tác (không dump JSON thô ra giao diện). */
    private String describeVideo(String videoPath) {
        if (videoPath == null || videoPath.isBlank()) return "Đã cập nhật video đóng gói.";
        String s = videoPath.trim();
        if (!s.startsWith("{")) return "Đã lưu video đóng gói.";
        java.util.List<String> parts = new java.util.ArrayList<>();
        if (s.contains("\"pano\":\"")) parts.add("toàn cảnh");
        if (s.contains("\"qr\":\"")) parts.add("cam QR");
        if (s.contains("\"merged\":\"")) parts.add("video ghép");
        return parts.isEmpty() ? "Đã lưu video đóng gói."
                : "Đã lưu video đóng gói (" + String.join(" + ", parts) + ").";
    }

    /** Tra cứu nhanh thông tin biến thể theo SKU HOẶC barcode (an toàn, không lộ giá vốn). */
    public ProductVariant lookupBySku(String code) {
        return resolveVariant(code != null ? code : "");
    }

    /**
     * Tìm biến thể theo TÊN / SKU / barcode gõ tay (khi sản phẩm chưa có barcode hoặc barcode lỗi).
     * Giới hạn số dòng để dropdown ở trạm đóng gói gọn.
     */
    public java.util.List<ProductVariant> searchVariants(String keyword, int limit) {
        String k = keyword != null ? keyword.trim() : "";
        if (k.length() < 2) return java.util.List.of();
        java.util.List<ProductVariant> all = variantRepository.searchAndFilterVariants(k, null, null, null, null, null);
        return all.size() > limit ? all.subList(0, limit) : all;
    }

    /** Tìm biến thể theo SKU trước, không thấy thì theo barcode. */
    private ProductVariant resolveVariant(String code) {
        String c = code != null ? code.trim() : "";
        if (c.isEmpty()) throw new RuntimeException("Thiếu mã sản phẩm!");
        ProductVariant v = variantRepository.findBySku(c).orElse(null);
        if (v == null) {
            java.util.List<ProductVariant> byBarcode = variantRepository.findAllByBarcode(c);
            if (!byBarcode.isEmpty()) v = byBarcode.get(0);
        }
        if (v == null) throw new RuntimeException("Không tìm thấy sản phẩm có mã: " + code);
        return v;
    }

    /** Nạp đơn nháp kèm chi tiết để trạm đóng gói tiếp tục làm (đơn không còn Nháp thì báo lỗi). */
    @Transactional(readOnly = true)
    public Order loadDraftOrder(String orderCode) {
        Order order = getDraftOrder(orderCode);
        order.getDetails().size();
        return order;
    }

    // ------------------------------------------------------------
    // ĐÓNG GÓI ĐƠN ĐÃ XÁC NHẬN (đơn website, đơn tạo ở màn Bán hàng...)
    // Đơn Nháp -> sửa thoải mái như trước. Đơn đã xác nhận -> chế độ SOÁT: quét SKU để đối chiếu,
    // quét serial để ghi vào dòng sản phẩm, gắn mã vận đơn, quay video; KHÔNG đổi sản phẩm/giá/số lượng
    // (đơn đã trừ kho + ghi sổ quỹ, muốn sửa thì sửa ở trang chi tiết đơn).
    // ------------------------------------------------------------

    /** Nạp đơn bất kỳ (trừ đơn đã huỷ / hoàn trả) để đóng gói & quay video. */
    @Transactional(readOnly = true)
    public Order loadOrderForPacking(String orderCode) {
        Order order = orderRepository.findByOrderCode(orderCode)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy đơn hàng: " + orderCode));
        if (OrderStatusConstant.CANCELLED.equals(order.getStatus()) || OrderStatusConstant.RETURNED.equals(order.getStatus())) {
            throw new RuntimeException("Đơn " + orderCode + " đã huỷ / hoàn trả, không đóng gói được!");
        }
        order.getDetails().size();
        return order;
    }

    /**
     * Soát 1 sản phẩm quét được trên đơn đã xác nhận. Có serial -> ghi vào dòng còn thiếu serial
     * (dòng SL > 1 thì tách ra 1 dòng SL 1 mang serial; tổng tiền, tồn kho không đổi vì cùng SKU, cùng giá).
     */
    @Transactional
    public Order verifyScan(String orderCode, String scannedCode, String serialNumber) {
        Order order = loadForVerify(orderCode);
        ProductVariant variant = resolveVariant(scannedCode);
        String sku = variant.getSku();
        java.util.List<OrderDetail> lines = order.getDetails().stream()
                .filter(d -> sku.equals(d.getSku()) && (d.getIsCustom() == null || !d.getIsCustom())).toList();
        if (lines.isEmpty()) {
            throw new RuntimeException("Sản phẩm " + sku + " KHÔNG có trong đơn này — kiểm tra lại hàng đang đóng!");
        }
        String serial = emptyToNull(serialNumber);
        if (serial == null) {
            order.getDetails().size();
            return order;
        }
        for (OrderDetail d : order.getDetails()) {
            if (serial.equalsIgnoreCase(d.getSerialNumber() != null ? d.getSerialNumber() : "")) {
                throw new RuntimeException("Serial " + serial + " đã quét cho đơn này rồi!");
            }
        }
        OrderDetail target = lines.stream().filter(d -> d.getSerialNumber() == null).findFirst()
                .orElseThrow(() -> new RuntimeException("Sản phẩm " + sku + " đã đủ serial theo số lượng trong đơn!"));
        if (target.getQuantity() == null || target.getQuantity() <= 1) {
            target.setSerialNumber(serial);
        } else {
            target.setQuantity(target.getQuantity() - 1);
            target.setTotalPrice(target.getUnitPrice().multiply(BigDecimal.valueOf(target.getQuantity())));
            OrderDetail one = OrderDetail.builder()
                    .order(order).product(target.getProduct()).sku(target.getSku())
                    .productName(target.getProductName()).quantity(1)
                    .unitPrice(target.getUnitPrice()).costPrice(target.getCostPrice())
                    .discount(target.getDiscount()).totalPrice(target.getUnitPrice())
                    .note(target.getNote()).isCustom(false).serialNumber(serial)
                    .warrantyMonths(target.getWarrantyMonths())
                    .warrantyStartDate(target.getWarrantyStartDate()).warrantyEndDate(target.getWarrantyEndDate())
                    .build();
            order.getDetails().add(one);
        }
        addActivity(order, "Quét serial", "Ghi serial " + serial + " cho " + target.getProductName() + " (trạm đóng gói)");
        return orderRepository.save(order);
    }

    /** Gắn mã vận đơn quét được vào đơn đã xác nhận (vd đơn website chưa có vận đơn). */
    @Transactional
    public Order attachTracking(String orderCode, String trackingCode) {
        Order order = loadForVerify(orderCode);
        String t = emptyToNull(trackingCode);
        if (t == null) throw new RuntimeException("Thiếu mã vận đơn!");
        Order other = orderRepository.findFirstByTrackingCodeOrderByCreatedAtDesc(t).orElse(null);
        if (other != null && !other.getId().equals(order.getId())) {
            throw new RuntimeException("Vận đơn " + t + " đã thuộc đơn " + other.getOrderCode() + "!");
        }
        if (order.getTrackingCode() != null && !order.getTrackingCode().isBlank() && !order.getTrackingCode().equals(t)) {
            throw new RuntimeException("Đơn " + orderCode + " đã có vận đơn " + order.getTrackingCode() + ", không ghi đè!");
        }
        if (!t.equals(order.getTrackingCode())) {
            order.setTrackingCode(t);
            addActivity(order, "Gắn vận đơn", "Gắn mã vận đơn " + t + " tại trạm đóng gói");
        }
        order.getDetails().size();
        return orderRepository.save(order);
    }

    /** Đơn của 1 kênh (vd Website) chưa có video đóng gói. */
    @Transactional(readOnly = true)
    public java.util.List<Order> awaitingPacking(String channelCode) {
        java.util.List<Order> list = orderRepository.findAwaitingPacking(channelCode);
        list.forEach(o -> o.getDetails().size());
        return list;
    }

    private Order loadForVerify(String orderCode) {
        Order order = orderRepository.findByOrderCode(orderCode)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy đơn hàng: " + orderCode));
        String st = order.getStatus();
        if (OrderStatusConstant.CANCELLED.equals(st) || OrderStatusConstant.RETURNED.equals(st)) {
            throw new RuntimeException("Đơn " + orderCode + " đã huỷ / hoàn trả!");
        }
        return order;
    }

    // ------------------------------------------------------------
    private Order getDraftOrder(String orderCode) {
        Order order = orderRepository.findByOrderCode(orderCode)
                .orElseThrow(() -> new RuntimeException("Không tìm thấy đơn hàng: " + orderCode));
        if (!OrderStatusConstant.DRAFT.equals(order.getStatus())) {
            throw new RuntimeException("Đơn " + orderCode + " không còn ở trạng thái Nháp, không thể chỉnh sửa từ trạm đóng gói!");
        }
        return order;
    }

    /** Đơn nhập từ website (mã tham chiếu WEB-...): sản phẩm/tiền/khách lấy từ web, trạm chỉ soát + quay video. */
    public static boolean isWebOrder(Order order) {
        String ref = order.getReferenceCode();
        return ref != null && ref.startsWith("WEB-");
    }

    /** Đơn Nháp do trạm tạo, được thêm/sửa/xoá sản phẩm. Đơn website (kể cả Nháp vì thiếu hàng) thì không. */
    private Order getEditableOrder(String orderCode) {
        Order order = getDraftOrder(orderCode);
        if (isWebOrder(order)) {
            throw new RuntimeException("Đơn " + orderCode + " là đơn website: sản phẩm và thông tin khách lấy từ web,"
                    + " trạm đóng gói chỉ soát hàng và quay video (sửa đơn ở trang chi tiết đơn).");
        }
        return order;
    }

    private void recalcTotal(Order order) {
        BigDecimal total = BigDecimal.ZERO;
        for (OrderDetail d : order.getDetails()) {
            if (d.getTotalPrice() != null) total = total.add(d.getTotalPrice());
        }
        order.setTotalAmount(total);
    }

    private String composeRecipient(String name, String phone, String address) {
        StringBuilder sb = new StringBuilder();
        if (name != null && !name.isBlank()) sb.append(name.trim());
        if (phone != null && !phone.isBlank()) sb.append(sb.length() > 0 ? " - " : "").append(phone.trim());
        if (address != null && !address.isBlank()) sb.append(sb.length() > 0 ? " - " : "").append(address.trim());
        return sb.length() > 0 ? sb.toString() : null;
    }

    private String emptyToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private void addActivity(Order order, String action, String description) {
        OrderActivity activity = OrderActivity.builder()
                .order(order).action(action).description(description)
                .createdBy(getCurrentUser()).createdAt(LocalDateTime.now()).build();
        if (order.getActivities() == null) order.setActivities(new ArrayList<>());
        order.getActivities().add(activity);
    }

    private String getCurrentUser() {
        try {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getPrincipal())) {
                if (auth.getPrincipal() instanceof com.oms.module.account.entity.User u) {
                    return u.getFullName();
                }
                return auth.getName();
            }
        } catch (Exception ignored) {
        }
        return "Hệ thống";
    }
}
