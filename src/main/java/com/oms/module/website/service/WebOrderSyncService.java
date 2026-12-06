package com.oms.module.website.service;

import com.oms.config.exception.BusinessException;
import com.oms.module.customer.entity.Customer;
import com.oms.module.customer.repository.CustomerRepository;
import com.oms.module.customer.service.CustomerService;
import com.oms.module.notification.entity.Notification;
import com.oms.module.notification.service.NotificationService;
import com.oms.module.order.dto.OrderDetailRequest;
import com.oms.module.order.dto.OrderRequest;
import com.oms.module.order.entity.Order;
import com.oms.module.order.entity.OrderDetail;
import com.oms.module.order.repository.OrderRepository;
import com.oms.module.order.service.OrderService;
import com.oms.module.packing.service.PackingService;
import com.oms.module.product.entity.ProductVariant;
import com.oms.module.product.repository.ProductVariantRepository;
import com.oms.module.website.client.WooClient;
import com.oms.module.website.entity.WebOrderSync;
import com.oms.module.website.entity.WebProductLink;
import com.oms.module.website.repository.WebOrderSyncRepository;
import com.oms.module.website.repository.WebProductLinkRepository;
import com.oms.utility.TextUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

import static com.oms.constant.CommonConstants.OrderStatusConstant.*;
import static com.oms.constant.CommonConstants.PaymentStatusConstant.PAID;
import static com.oms.constant.CommonConstants.PaymentStatusConstant.UNPAID;

/**
 * Nhận đơn từ website (WooCommerce) vào OMS.
 * <ul>
 *   <li>Đơn đã đặt xong (processing / on-hold / completed) -> tạo đơn OMS "Đã xác nhận", trừ kho chi nhánh chính ngay.
 *       Không đủ hàng -> tạo đơn Nháp + thông báo để nhân viên xử lý.</li>
 *   <li>Đơn huỷ / hoàn tiền / thất bại trên web -> huỷ đơn OMS (nhả kho).</li>
 *   <li>Đơn chờ thanh toán (pending) -> chưa tạo, đợi khách thanh toán xong.</li>
 *   <li>Web sửa đơn khi OMS chưa đóng gói -> cập nhật lại sản phẩm/tiền; đã đóng gói rồi -> chỉ cảnh báo.</li>
 * </ul>
 * Mã tham chiếu đơn OMS = "WEB-{số đơn web}"; bảng web_order_syncs (khoá = ID đơn web) chống tạo trùng.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WebOrderSyncService {

    public static final String REF_PREFIX = "WEB-";
    public static final String KEY_SYNC_START_AT = "WOO_SYNC_START_AT";
    static final String CUSTOMER_NOTE = "Khách từ website mechkey.vn";
    private static final Set<String> CANCEL_STATUSES = Set.of("cancelled", "refunded", "failed");
    private static final Set<String> WAITING_STATUSES = Set.of("pending", "checkout-draft", "draft", "auto-draft", "trash");
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Duration OVERLAP = Duration.ofMinutes(10);
    /** Lỗi liên tiếp quá số lần này thì thôi tự thử lại (báo chuông, chờ người xử lý / bấm "Nhập đơn web"). */
    public static final int MAX_ATTEMPTS = 10;

    private final WooClient wooClient;
    private final WebOrderSyncRepository syncRepository;
    private final WebProductLinkRepository linkRepository;
    private final ProductVariantRepository variantRepository;
    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final CustomerService customerService;
    private final CustomerRepository customerRepository;
    private final NotificationService notificationService;
    private final WebSyncSupport support;
    private final PlatformTransactionManager txManager;

    /** UPDATE_FAILED: web đã sửa đơn nhưng OMS chưa cập nhật được (vd thiếu hàng) -> sẽ tự thử lại như ERROR. */
    public enum Outcome { CREATED, CREATED_DRAFT, UPDATED, CANCELLED, SKIPPED, WAITING, BEFORE_START, WARNING, UPDATE_FAILED, ERROR }

    public record Result(long wooOrderId, String number, Outcome outcome, String orderCode, String message) {
    }

    public record PullResult(int fetched, int created, int updated, int cancelled, int problems, List<String> messages) {
    }

    private record Built(OrderRequest request, List<String> warnings) {
    }

    // ------------------------------------------------------------------ quét định kỳ

    /** Lấy các đơn web thay đổi từ lần quét trước (lùi 10 phút để không sót) rồi đồng bộ từng đơn. */
    public PullResult pullRecent() {
        Instant runStart = Instant.now();
        Instant startAt = syncStartAt();
        String last = support.getSetting(WebSyncSupport.KEY_ORDER_PULL_AT);
        Instant since = last != null ? Instant.parse(last).minus(OVERLAP) : startAt;
        if (since.isBefore(startAt.minus(OVERLAP))) since = startAt.minus(OVERLAP);

        List<JsonNode> orders = wooClient.listOrdersModifiedAfter(since);
        List<Result> results = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (JsonNode o : orders) {
            seen.add(o.path("id").asLong());
            results.add(upsert(o, false));
        }
        // Thử lại các đơn lần trước lỗi (mất kết nối giữa chừng, thiếu hàng khi web sửa đơn...), tối đa MAX_ATTEMPTS lần
        for (WebOrderSync s : syncRepository.findRetryable(MAX_ATTEMPTS, org.springframework.data.domain.PageRequest.of(0, 20))) {
            if (seen.contains(s.getWooOrderId())) continue;
            try {
                results.add(upsert(wooClient.getOrder(s.getWooOrderId()), false));
            } catch (Exception e) {
                log.warn("Thử lại đơn web #{} lỗi: {}", s.getWooNumber(), e.getMessage());
            }
        }
        support.putSetting(WebSyncSupport.KEY_ORDER_PULL_AT, runStart.toString(), "Mốc quét đơn website gần nhất");
        return summarize(orders.size(), results);
    }

    /** Đồng bộ 1 đơn theo ID web (webhook, nút "Nhập đơn web"). force = nhập cả đơn đặt trước khi bật đồng bộ. */
    public Result syncById(long wooOrderId, boolean force) {
        return upsert(wooClient.getOrder(wooOrderId), force);
    }

    /** Mốc bật đồng bộ: đơn đặt trước mốc này không tự nhập (tránh trừ kho lại các đơn cũ đã xử lý tay). */
    public Instant syncStartAt() {
        String s = support.getSetting(KEY_SYNC_START_AT);
        if (s != null) return Instant.parse(s);
        Instant now = Instant.now();
        support.putSetting(KEY_SYNC_START_AT, now.toString(),
                "Mốc bắt đầu nhận đơn website: đơn đặt trước mốc này không tự nhập vào OMS");
        return now;
    }

    public List<WebOrderSync> recent() {
        return syncRepository.findTop20ByOrderBySyncedAtDesc();
    }

    public List<WebOrderSync> problems() {
        return syncRepository.findTop20ByLastErrorIsNotNullOrderBySyncedAtDesc();
    }

    // ------------------------------------------------------------------ đồng bộ 1 đơn

    /** synchronized: webhook và lịch quét có thể cùng gửi 1 đơn -> xử lý tuần tự, không tạo 2 đơn OMS. */
    public synchronized Result upsert(JsonNode o, boolean force) {
        long id = o.path("id").asLong();
        String number = o.path("number").asText(String.valueOf(id));
        String status = o.path("status").asText("");
        WebOrderSync sync = syncRepository.findById(id).orElseGet(() -> WebOrderSync.builder().wooOrderId(id).build());
        String hash = hash(o);
        boolean failedBefore = sync.getOrderCode() == null && sync.getLastError() != null;
        if (!force && hash.equals(sync.getDataHash()) && !failedBefore) {
            return new Result(id, number, Outcome.SKIPPED, sync.getOrderCode(), null);
        }
        sync.setWooNumber(number);
        Result r;
        try {
            r = apply(o, sync, id, number, status, force);
            if (r.orderCode() != null) sync.setOrderCode(r.orderCode());
            if (r.outcome() == Outcome.UPDATE_FAILED) {
                sync.setDataHash(null); // chưa áp dụng được -> lần quét sau thử lại
                sync.setLastError(r.message());
                countFailure(sync, number);
            } else {
                sync.setDataHash(hash);
                sync.setAttempts(0);
                boolean problem = r.outcome() == Outcome.CREATED_DRAFT || r.outcome() == Outcome.WARNING
                        || ((r.outcome() == Outcome.CREATED || r.outcome() == Outcome.UPDATED) && r.message() != null);
                sync.setLastError(problem ? r.message() : null);
            }
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            log.warn("Đồng bộ đơn web #{} lỗi: {}", number, msg);
            sync.setDataHash(null);
            sync.setLastError(msg);
            countFailure(sync, number);
            r = new Result(id, number, Outcome.ERROR, sync.getOrderCode(), msg);
        }
        sync.setWooStatus(status);
        sync.setSyncedAt(LocalDateTime.now());
        syncRepository.save(sync);
        if (r.outcome() != Outcome.SKIPPED) {
            log.info("Đơn web #{} ({}): {} {}", number, status, r.outcome(), r.message() != null ? "- " + r.message() : "");
        }
        return r;
    }

    /** Đếm lỗi liên tiếp; đúng lần chạm MAX_ATTEMPTS thì báo chuông (sau đó thôi tự thử lại). */
    private void countFailure(WebOrderSync sync, String number) {
        int n = (sync.getAttempts() != null ? sync.getAttempts() : 0) + 1;
        sync.setAttempts(n);
        if (n == MAX_ATTEMPTS) {
            String msg = "Đã thử " + n + " lần không được: " + sync.getLastError()
                    + ". OMS thôi tự thử lại; xử lý xong bấm \"Nhập đơn web\" ở trang Đồng bộ website.";
            if (sync.getOrderCode() != null) {
                alert(sync.getOrderCode(), number, "Web đã sửa đơn, OMS chưa cập nhật", msg);
            } else {
                notificationService.create("Đơn web #" + number + " đồng bộ lỗi nhiều lần", msg,
                        Notification.NotificationType.ORDER, "/ui/settings/web-sync");
            }
        }
    }

    /**
     * Gắn nhãn cảnh báo lên đơn OMS (hiện đỏ ở danh sách / chi tiết đơn / trạm đóng gói đến khi bấm "Đã xử lý")
     * và báo chuông — chỉ báo chuông lần đầu, đơn đã mang đúng cảnh báo này thì thôi.
     */
    private void alert(String orderCode, String number, String label, String detail) {
        boolean isNew = true;
        try {
            isNew = orderService.flagWebAlert(orderCode, label, detail);
        } catch (Exception e) {
            log.warn("Không gắn được cảnh báo web lên đơn {}: {}", orderCode, e.getMessage());
        }
        if (isNew) {
            notificationService.create("Đơn web #" + number + ": " + label, detail,
                    Notification.NotificationType.ORDER, "/ui/orders/detail/" + orderCode);
        }
    }

    private Result apply(JsonNode o, WebOrderSync sync, long id, String number, String status, boolean force) {
        String ref = REF_PREFIX + number;
        Order existing = findExisting(sync, ref);

        if (CANCEL_STATUSES.contains(status)) {
            if (existing == null) return new Result(id, number, Outcome.WAITING, null, "Đơn đã huỷ trên web, OMS chưa có đơn này");
            String st = existing.getStatus();
            if (CANCELLED.equals(st) || RETURNED.equals(st)) {
                return new Result(id, number, Outcome.SKIPPED, existing.getOrderCode(), null);
            }
            if (existing.getPackingVideoPath() != null || SHIPPING.equals(st) || COMPLETED.equals(st)) {
                // Hàng đã đóng gói / đang giao / đã giao: huỷ tự động sẽ cộng kho ảo và ghi hoàn tiền -> để người xử lý (Trả hàng)
                String label = "refunded".equals(status) ? "Web đã hoàn tiền"
                        : "failed".equals(status) ? "Web: thanh toán thất bại" : "Web đã huỷ đơn";
                String warn = label + " nhưng đơn OMS đã " + (existing.getPackingVideoPath() != null && !SHIPPING.equals(st)
                        && !COMPLETED.equals(st) ? "đóng gói" : "giao/hoàn thành")
                        + " — OMS không tự huỷ. Chưa gửi thì giữ hàng lại rồi huỷ đơn; đã gửi thì liên hệ khách/đơn vị vận chuyển,"
                        + " hàng quay về thì tạo phiếu Trả hàng. Xong bấm \"Đã xử lý\".";
                alert(existing.getOrderCode(), number, label, warn);
                return new Result(id, number, Outcome.WARNING, existing.getOrderCode(), warn);
            }
            orderService.changeStatus(existing.getOrderCode(), CANCELLED);
            return new Result(id, number, Outcome.CANCELLED, existing.getOrderCode(), null);
        }
        if ("trash".equals(status) && existing != null && !CANCELLED.equals(existing.getStatus())
                && !RETURNED.equals(existing.getStatus())) {
            String warn = "Đơn đã bị xoá (thùng rác) trên web nhưng đơn OMS vẫn còn (" + existing.getStatus()
                    + ") — kiểm tra rồi huỷ tay nếu khách không mua.";
            alert(existing.getOrderCode(), number, "Web đã xoá đơn", warn);
            return new Result(id, number, Outcome.WARNING, existing.getOrderCode(), warn);
        }
        if (WAITING_STATUSES.contains(status)) {
            return new Result(id, number, existing == null ? Outcome.WAITING : Outcome.SKIPPED,
                    existing != null ? existing.getOrderCode() : null, null);
        }
        if (existing == null) {
            LocalDateTime created = createdAt(o);
            LocalDateTime start = LocalDateTime.ofInstant(syncStartAt(), VN);
            if (!force && created != null && created.isBefore(start)) {
                return new Result(id, number, Outcome.BEFORE_START, null, null);
            }
            return create(o, id, number, ref);
        }
        return update(existing, o, id, number, ref, status);
    }

    private Result create(JsonNode o, long id, String number, String ref) {
        Built b = build(o, number, ref, null);
        OrderRequest req = b.request();
        req.setStatus(CREATED);
        try {
            Order created = orderService.createOrder(req);
            String warn = joinOrNull(b.warnings());
            if (warn != null) {
                // Đơn vẫn nhận (không lỡ đơn) nhưng có dòng chưa trừ kho / tiền lệch -> gắn nhãn lên đơn + báo chuông
                alert(created.getOrderCode(), number, "Đơn web cần kiểm tra", warn);
            }
            return new Result(id, number, Outcome.CREATED, created.getOrderCode(), warn);
        } catch (BusinessException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.contains("đã tồn tại")) {
                Order dup = orderRepository.findFirstByReferenceCodeOrderByCreatedAtDesc(ref).orElse(null);
                return new Result(id, number, Outcome.SKIPPED, dup != null ? dup.getOrderCode() : null, null);
            }
            // Không trừ kho được (thiếu hàng / chưa nhập kho chi nhánh...) -> vẫn giữ đơn ở dạng Nháp
            req.setStatus(DRAFT);
            Order draft = orderService.createOrder(req);
            String warn = "Chưa trừ kho được: " + msg + " → đơn để Nháp, kiểm tra rồi bấm xác nhận.";
            notificationService.create("Đơn web #" + number + " cần xử lý", warn,
                    Notification.NotificationType.ORDER, "/ui/orders/detail/" + draft.getOrderCode());
            List<String> all = new ArrayList<>(List.of(warn));
            all.addAll(b.warnings());
            return new Result(id, number, Outcome.CREATED_DRAFT, draft.getOrderCode(), String.join(" • ", all));
        }
    }

    private Result update(Order existing, JsonNode o, long id, String number, String ref, String status) {
        String code = existing.getOrderCode();
        String st = existing.getStatus();
        if (CANCELLED.equals(st)) {
            return new Result(id, number, Outcome.WARNING, code,
                    "Web đang ở trạng thái \"" + status + "\" nhưng đơn OMS đã huỷ — kiểm tra tay.");
        }
        Built b = build(o, number, ref, existing);
        boolean packed = existing.getPackingVideoPath() != null
                || SHIPPING.equals(st) || COMPLETED.equals(st) || RETURNED.equals(st);
        boolean itemsChanged = !itemsSignature(b.request().getDetails()).equals(itemsSignature(existing.getDetails()))
                || b.request().getShippingFee().compareTo(nz(existing.getShippingFee())) != 0
                || b.request().getDiscountAmount().compareTo(nz(existing.getDiscountAmount())) != 0;
        boolean paymentChanged = !Objects.equals(b.request().getPaymentStatus(), existing.getPaymentStatus())
                || nz(b.request().getAmountPaid()).compareTo(nz(existing.getAmountPaid())) != 0
                || nz(b.request().getCodAmount()).compareTo(nz(existing.getCodAmount())) != 0;
        if (packed) {
            if (!itemsChanged) return new Result(id, number, Outcome.SKIPPED, code, null);
            String warn = "Web đã đổi sản phẩm/tiền sau khi OMS đóng gói — OMS giữ nguyên đơn cũ. Mở đơn trên web so lại,"
                    + " chưa gửi thì sửa đơn OMS cho khớp, đã gửi thì liên hệ khách. Xong bấm \"Đã xử lý\".";
            alert(code, number, "Web đã sửa đơn sau đóng gói", warn);
            return new Result(id, number, Outcome.WARNING, code, warn);
        }
        if (!itemsChanged && !paymentChanged
                && Objects.equals(b.request().getShippingAddress(), existing.getShippingAddress())) {
            return new Result(id, number, Outcome.SKIPPED, code, null);
        }
        OrderRequest req = b.request();
        req.setStatus(st);
        try {
            orderService.updateOrder(code, req);
        } catch (BusinessException e) {
            return new Result(id, number, Outcome.UPDATE_FAILED, code, "Web đã sửa đơn nhưng OMS chưa cập nhật được: " + e.getMessage());
        }
        return new Result(id, number, Outcome.UPDATED, code, joinOrNull(b.warnings()));
    }

    // ------------------------------------------------------------------ dựng đơn OMS từ đơn web

    private Built build(JsonNode o, String number, String ref, Order existing) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        return tx.execute(st -> buildInTx(o, number, ref, existing));
    }

    private Built buildInTx(JsonNode o, String number, String ref, Order existing) {
        List<String> warnings = new ArrayList<>();
        JsonNode billing = o.path("billing");
        JsonNode shipping = o.path("shipping");
        String name = firstNonBlank(fullName(shipping), fullName(billing));
        String phone = firstNonBlank(text(shipping, "phone"), text(billing, "phone"));
        String address = firstNonBlank(address(shipping), address(billing));
        String email = text(billing, "email");

        Customer customer;
        if (existing != null) {
            customer = existing.getCustomer();
        } else {
            customer = customerService.findOrCreateForOrder(name, phone, address, CUSTOMER_NOTE);
            if (email != null && (customer.getEmail() == null || customer.getEmail().isBlank())) {
                customer.setEmail(email);
                customerRepository.save(customer);
            }
        }

        OrderRequest req = new OrderRequest();
        req.setCustomerCode(customer.getCode());
        req.setReferenceCode(ref);
        req.setSalesChannelCode(existing != null && existing.getSalesChannelCode() != null
                ? existing.getSalesChannelCode() : support.ensureChannelCode());
        req.setBranchId(existing != null && existing.getBranchId() != null ? existing.getBranchId() : support.mainBranchId());
        req.setShippingType(existing != null && existing.getShippingType() != null ? existing.getShippingType() : "MANUAL");
        req.setShippingAddress(TextUtil.normalizeAddress(compose(name, phone, address)));
        req.setNote(existing != null ? existing.getNote() : buildNote(o, number));
        req.setCreatedAt(existing != null ? existing.getCreatedAt() : createdAt(o));
        if (existing != null) {
            // Giữ nguyên các thông tin nhân viên đã nhập trên OMS (vận chuyển, hoá đơn)
            req.setShipFromBranchId(existing.getShipFromBranchId());
            req.setShippingPartner(existing.getShippingPartner());
            req.setTrackingCode(existing.getTrackingCode());
            req.setExpectedDeliveryDate(existing.getExpectedDeliveryDate());
            req.setShipWeight(existing.getShipWeight());
            req.setInvoiceTaxCode(existing.getInvoiceTaxCode());
            req.setInvoiceCompanyName(existing.getInvoiceCompanyName());
            req.setInvoiceCompanyAddress(existing.getInvoiceCompanyAddress());
        }

        // Serial đã quét ở trạm đóng gói (nếu có) -> giữ lại khi dựng lại dòng sản phẩm
        Map<String, Deque<String>> serials = new HashMap<>();
        if (existing != null) {
            for (OrderDetail d : existing.getDetails()) {
                if (d.getSerialNumber() != null && d.getSku() != null) {
                    serials.computeIfAbsent(d.getSku(), k -> new ArrayDeque<>()).add(d.getSerialNumber());
                }
            }
        }

        BigDecimal shippingFee = dec(o.path("shipping_total"));
        BigDecimal discount = dec(o.path("discount_total"));
        BigDecimal itemsTotal = BigDecimal.ZERO;
        List<OrderDetailRequest> details = new ArrayList<>();
        Map<String, Long> linkByKey = new HashMap<>();
        for (WebProductLink l : linkRepository.findAll()) linkByKey.put(l.getWooProductId() + ":" + l.getWooVariationId(), l.getVariantId());

        for (JsonNode li : o.path("line_items")) {
            int qty = li.path("quantity").asInt(0);
            if (qty <= 0) continue;
            String lineName = li.path("name").asText("Sản phẩm website");
            BigDecimal subtotal = dec(li.path("subtotal"));
            BigDecimal unit = subtotal.divide(BigDecimal.valueOf(qty), 0, RoundingMode.HALF_UP);
            long pid = li.path("product_id").asLong();
            long vid = li.path("variation_id").asLong();
            ProductVariant v = resolveVariant(linkByKey.get(pid + ":" + vid), li.path("sku").asText(""));
            if (v != null) {
                Integer warranty = PackingService.parseWarrantyMonths(v.getProduct());
                Deque<String> sn = serials.getOrDefault(v.getSku(), new ArrayDeque<>());
                int left = qty;
                while (left > 0 && !sn.isEmpty()) {
                    details.add(line(v.getSku(), lineName, 1, unit, false, sn.poll(), warranty));
                    left--;
                }
                if (left > 0) details.add(line(v.getSku(), lineName, left, unit, false, null, warranty));
            } else {
                String sku = li.path("sku").asText("").isBlank()
                        ? "WEB-" + pid + (vid > 0 ? "-" + vid : "") : li.path("sku").asText().trim();
                details.add(line(sku, lineName, qty, unit, true, null, null));
                warnings.add("\"" + lineName + "\" chưa ghép với sản phẩm OMS nên không trừ kho");
            }
            itemsTotal = itemsTotal.add(unit.multiply(BigDecimal.valueOf(qty)));
        }
        for (JsonNode fee : o.path("fee_lines")) {
            BigDecimal t = dec(fee.path("total"));
            if (t.signum() > 0) {
                details.add(line("WEB-FEE", "Phí: " + fee.path("name").asText(""), 1, t, true, null, null));
                itemsTotal = itemsTotal.add(t);
            } else if (t.signum() < 0) {
                discount = discount.add(t.negate());
            }
        }
        BigDecimal tax = dec(o.path("total_tax"));
        if (tax.signum() > 0) {
            details.add(line("WEB-TAX", "Thuế (website)", 1, tax, true, null, null));
            itemsTotal = itemsTotal.add(tax);
        }
        if (details.isEmpty()) throw new BusinessException("Đơn web #" + number + " không có sản phẩm nào.");

        // Khớp tổng tiền với web (lệch do làm tròn / giảm giá theo dòng) -> dồn phần lệch vào chiết khấu
        BigDecimal webTotal = dec(o.path("total"));
        BigDecimal omsTotal = itemsTotal.add(shippingFee).subtract(discount);
        BigDecimal diff = omsTotal.subtract(webTotal);
        if (diff.signum() != 0) {
            if (discount.add(diff).signum() >= 0) {
                discount = discount.add(diff);
                if (diff.abs().compareTo(BigDecimal.valueOf(1000)) > 0) {
                    warnings.add("Tổng tiền OMS lệch web " + diff.toPlainString() + "đ, đã chỉnh vào chiết khấu");
                }
            } else {
                warnings.add("Tổng tiền OMS (" + omsTotal.toPlainString() + "đ) khác web (" + webTotal.toPlainString() + "đ)");
            }
        }
        req.setDetails(details);
        req.setShippingFee(shippingFee);
        req.setDiscountAmount(discount);
        req.setTotalAmount(webTotal);

        // Thanh toán: COD -> thu hộ; đã trả (chuyển khoản/cổng thanh toán) -> Đã thanh toán; còn lại chờ chuyển khoản
        String pm = o.path("payment_method").asText("");
        boolean paid = !o.path("date_paid_gmt").asText("").isBlank() || "completed".equals(o.path("status").asText());
        if ("cod".equalsIgnoreCase(pm)) {
            req.setPaymentStatus(UNPAID);
            req.setPaymentMethod(null);
            req.setCodAmount(webTotal);
            req.setAmountPaid(BigDecimal.ZERO);
        } else if (paid) {
            req.setPaymentStatus(PAID);
            req.setPaymentMethod("TRANSFER");
            req.setCodAmount(BigDecimal.ZERO);
            req.setAmountPaid(webTotal);
        } else {
            req.setPaymentStatus(UNPAID);
            req.setPaymentMethod("TRANSFER");
            req.setCodAmount(BigDecimal.ZERO);
            req.setAmountPaid(BigDecimal.ZERO);
        }
        if (existing != null && nz(existing.getAmountPaid()).compareTo(nz(req.getAmountPaid())) > 0) {
            // Nhân viên đã ghi nhận tiền trên OMS (vd khách chuyển khoản) -> không ghi đè xuống
            req.setAmountPaid(existing.getAmountPaid());
            req.setPaymentStatus(existing.getPaymentStatus());
            req.setPaymentMethod(existing.getPaymentMethod());
            req.setCodAmount(existing.getCodAmount());
        }
        return new Built(req, warnings);
    }

    private ProductVariant resolveVariant(Long linkedVariantId, String webSku) {
        if (linkedVariantId != null) {
            ProductVariant v = variantRepository.findById(linkedVariantId).orElse(null);
            if (v != null) return v;
        }
        String s = webSku == null ? "" : webSku.trim();
        if (s.isEmpty()) return null;
        ProductVariant v = variantRepository.findBySku(s).orElse(null);
        if (v != null) return v;
        List<ProductVariant> byBarcode = variantRepository.findAllByBarcode(s);
        // Mã vạch dùng chung cho nhiều phân loại (vd EAN hãng chung các màu) -> không đoán, để dòng chưa ghép
        return byBarcode.size() == 1 ? byBarcode.get(0) : null;
    }

    private static OrderDetailRequest line(String sku, String name, int qty, BigDecimal unit, boolean custom,
                                           String serial, Integer warranty) {
        OrderDetailRequest d = new OrderDetailRequest();
        d.setSku(sku);
        d.setName(name);
        d.setQuantity(qty);
        d.setUnitPrice(unit);
        d.setIsCustom(custom);
        d.setCostPrice(custom ? BigDecimal.ZERO : null);
        d.setSerialNumber(serial);
        d.setWarrantyMonths(warranty);
        return d;
    }

    // ------------------------------------------------------------------ tiện ích

    /** Tìm đơn OMS đã nhập (theo nhật ký đồng bộ, rồi theo mã WEB-xxx), nạp sẵn dòng sản phẩm để dùng ngoài giao dịch. */
    private Order findExisting(WebOrderSync sync, String ref) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        return tx.execute(st -> {
            Order o = null;
            if (sync.getOrderCode() != null) o = orderRepository.findByOrderCode(sync.getOrderCode()).orElse(null);
            if (o == null) o = orderRepository.findFirstByReferenceCodeOrderByCreatedAtDesc(ref).orElse(null);
            if (o != null) o.getDetails().size();
            return o;
        });
    }

    /** Dấu vân tay các trường OMS dùng: web gửi lại đúng dữ liệu cũ thì bỏ qua. */
    static String hash(JsonNode o) {
        StringBuilder sb = new StringBuilder();
        sb.append(o.path("status").asText()).append('|').append(o.path("total").asText()).append('|')
                .append(o.path("shipping_total").asText()).append('|').append(o.path("discount_total").asText()).append('|')
                .append(o.path("total_tax").asText()).append('|').append(o.path("payment_method").asText()).append('|')
                .append(o.path("date_paid_gmt").asText()).append('|');
        for (String part : List.of("billing", "shipping")) {
            JsonNode a = o.path(part);
            for (String f : List.of("first_name", "last_name", "phone", "address_1", "address_2", "city", "state")) {
                sb.append(a.path(f).asText()).append(',');
            }
        }
        for (JsonNode li : o.path("line_items")) {
            sb.append(li.path("product_id").asText()).append(':').append(li.path("variation_id").asText()).append(':')
                    .append(li.path("quantity").asText()).append(':').append(li.path("subtotal").asText()).append(';');
        }
        for (JsonNode f : o.path("fee_lines")) sb.append(f.path("total").asText()).append(';');
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    private static String itemsSignature(List<?> lines) {
        Map<String, Integer> qty = new TreeMap<>();
        Map<String, BigDecimal> price = new TreeMap<>();
        for (Object x : lines) {
            String sku;
            int q;
            BigDecimal p;
            if (x instanceof OrderDetailRequest r) {
                sku = r.getSku();
                q = r.getQuantity();
                p = r.getUnitPrice();
            } else {
                OrderDetail d = (OrderDetail) x;
                sku = d.getSku();
                q = d.getQuantity();
                p = d.getUnitPrice();
            }
            qty.merge(sku, q, Integer::sum);
            price.put(sku, nz(p).stripTrailingZeros());
        }
        return qty + "|" + price;
    }

    static LocalDateTime createdAt(JsonNode o) {
        String g = o.path("date_created_gmt").asText("");
        if (g.isBlank()) return null;
        try {
            return LocalDateTime.parse(g).atOffset(ZoneOffset.UTC).atZoneSameInstant(VN).toLocalDateTime();
        } catch (Exception e) {
            return null;
        }
    }

    private static String buildNote(JsonNode o, String number) {
        StringBuilder sb = new StringBuilder("Đơn website #").append(number);
        String pmTitle = o.path("payment_method_title").asText("");
        if (!pmTitle.isBlank()) sb.append(" • ").append(pmTitle);
        String cn = o.path("customer_note").asText("");
        if (!cn.isBlank()) sb.append(" • Khách ghi chú: ").append(cn.trim());
        return sb.toString();
    }

    private static String fullName(JsonNode a) {
        String n = (a.path("last_name").asText("") + " " + a.path("first_name").asText("")).trim();
        return n.isBlank() ? null : n.replaceAll("\\s+", " ");
    }

    private static String address(JsonNode a) {
        List<String> parts = new ArrayList<>();
        for (String f : List.of("address_1", "address_2", "city", "state")) {
            String v = a.path(f).asText("").trim();
            if (!v.isEmpty() && parts.stream().noneMatch(p -> p.equalsIgnoreCase(v))) parts.add(v);
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private static String compose(String name, String phone, String address) {
        List<String> parts = new ArrayList<>();
        if (name != null) parts.add(name);
        if (phone != null) parts.add(phone);
        if (address != null) parts.add(address);
        return parts.isEmpty() ? null : String.join(" - ", parts);
    }

    private static String text(JsonNode n, String field) {
        String s = n.path(field).asText("").trim();
        return s.isEmpty() ? null : s;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b != null && !b.isBlank() ? b : null);
    }

    private static BigDecimal dec(JsonNode n) {
        String s = n.asText("").trim();
        if (s.isEmpty()) return BigDecimal.ZERO;
        try {
            return new BigDecimal(s).setScale(0, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static BigDecimal nz(BigDecimal b) {
        return b != null ? b : BigDecimal.ZERO;
    }

    private static String joinOrNull(List<String> l) {
        return l == null || l.isEmpty() ? null : String.join(" • ", l);
    }

    private static PullResult summarize(int fetched, List<Result> results) {
        int created = 0, updated = 0, cancelled = 0, problems = 0;
        List<String> msgs = new ArrayList<>();
        for (Result r : results) {
            switch (r.outcome()) {
                case CREATED -> created++;
                case CREATED_DRAFT -> { created++; problems++; }
                case UPDATED -> updated++;
                case CANCELLED -> cancelled++;
                case WARNING, UPDATE_FAILED, ERROR -> problems++;
                default -> { }
            }
            if (r.message() != null && r.outcome() != Outcome.WAITING) msgs.add("#" + r.number() + ": " + r.message());
        }
        return new PullResult(fetched, created, updated, cancelled, problems, msgs);
    }
}
