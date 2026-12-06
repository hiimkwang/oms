# Đồng bộ OMS ↔ website mechkey.vn

## Đồng bộ những gì

| Việc | Chiều | Khi nào |
|---|---|---|
| Tồn kho (số lượng còn bán được) | OMS → web | 2 phút/lần, chỉ những mã vừa thay đổi; 3h15 sáng đẩy lại toàn bộ |
| Hết hàng | OMS → web | Còn 0 → web hiện "Hết hàng" |
| Mã SKU | OMS → web | Chỉ điền khi sản phẩm trên web **chưa có** SKU, không ghi đè. Bỏ ghép → xoá lại SKU do OMS điền (SKU tự nhập trên web giữ nguyên) |
| Giá bán | OMS → web | **Tắt mặc định.** Bật rồi thì giá OMS = giá khách trả, đổi giá trong OMS → web đổi trong 2 phút (xem mục Giá bán) |
| Đơn hàng mới | web → OMS | Ngay khi khách đặt (webhook), và quét lại 2 phút/lần phòng khi lỡ |
| Khách hàng | web → OMS | Theo số điện thoại; chưa có thì tạo mới, ghi chú "Khách từ website mechkey.vn" |
| Tiền | web → OMS | COD → tiền thu hộ; đã chuyển khoản → ghi Đã thanh toán + sổ quỹ |
| Huỷ / hoàn đơn trên web | web → OMS | Đơn chưa đóng gói → OMS tự huỷ, trả lại tồn kho. Đơn **đã đóng gói / đang giao / đã giao** → OMS **không** tự huỷ, chỉ báo chuông (hàng quay về thì tạo phiếu Trả hàng) |

Đơn web vào OMS ở trạng thái **Đã xác nhận**, trừ tồn kho chi nhánh chính ngay (mã tham chiếu `WEB-<số đơn>`).
Đơn đặt **trước** ngày bật đồng bộ không tự nhập (nhập tay được ở trang Đồng bộ website nếu cần).

## Đóng gói và quay video đơn web

- **Trạm đóng gói** có khung "Đơn website chờ đóng gói" ở cột phải. Bấm vào một đơn → bật camera → quét mã vận đơn
  (gắn vào đơn) → quét từng sản phẩm/serial để soát → Hoàn tất (lưu video).
- Ở trang **chi tiết đơn** có nút **Đóng gói & quay video** mở thẳng đơn đó ở trạm.
- Đơn web không sửa được sản phẩm/giá ở trạm, chỉ soát. Quét nhầm sản phẩm không có trong đơn → báo đỏ.
  Kể cả đơn web đang **Nháp** (thiếu hàng): sửa ở trang chi tiết đơn, không sửa ở trạm.
- **Serial**: đơn chỉ có 1 loại sản phẩm thì quét serial thẳng vào ô Serial là được (không cần quét mã hộp trước);
  lỡ quét serial vào ô Sản phẩm thì trạm hỏi "ghi là serial?". Đơn nhiều loại sản phẩm: quét mã hộp trước rồi quét serial.
- Nút **Sửa SP** (cạnh "Mở đơn") mở trang sửa đơn ở tab mới để đổi sản phẩm / gõ serial tay; lưu xong quay lại tab
  trạm, danh sách tự cập nhật, video vẫn quay tiếp. Đổi **sản phẩm** của đơn web trong OMS thì sửa đơn trên web cho
  khớp, nếu không lần sau web cập nhật đơn có thể hiện nhãn "Web đã sửa đơn sau đóng gói" (chỉ sửa serial thì không sao).
- Dòng phí / sản phẩm web chưa ghép hiện "— không quét", không tính là thiếu serial.
- Đơn **chuyển khoản chưa nhận tiền** hiện chữ đỏ **CHƯA THANH TOÁN** trong danh sách chờ: chờ khách chuyển rồi hãy gửi.
- Camera đọc được mã đầu tiên khi đơn web chưa có vận đơn → trạm **hỏi lại** "đây có phải mã vận đơn?" (bấm Huỷ nếu
  camera đọc nhầm mã hộp / serial). Mã vận đơn đã gắn thì không đổi được ở trạm.

## Cài đặt (làm 1 lần)

### 1. Tạo khoá API trên web
WordPress → WooCommerce → Cài đặt → Nâng cao → REST API → **Thêm khoá**:
- Mô tả: `OMS`, Người dùng: tài khoản quản trị, Quyền: **Đọc/Ghi**.
- Bấm Tạo → chép **Consumer key** và **Consumer secret** (chỉ hiện 1 lần).

### 2. Điền khoá vào máy chủ OMS
Mở `/app/oms/config/application.properties` trên máy chủ, thêm cuối tệp (thay phần `<...>`):

```
app.woo.enabled=false
app.woo.consumer-key=<Consumer key>
app.woo.consumer-secret=<Consumer secret>
app.woo.webhook-secret=<một chuỗi bí mật tự đặt, dài ≥ 20 ký tự>
```

Khởi động lại OMS: `systemctl restart OMS`. Để `enabled=false` trước để ghép sản phẩm cho xong.

> Khoá chỉ nằm trên máy chủ, không đưa vào git, không gửi qua chat.

### 3. Ghép sản phẩm OMS ↔ web
OMS → Cài đặt → **Đồng bộ website**:
1. Bấm **Thử kết nối** → phải báo thành công.
2. Ở khung Ghép sản phẩm bấm **Tự ghép**: trùng SKU/mã vạch thì ghép ngay; tên khớp (cùng model, không có màu/switch
   trái nhau) cũng tự ghép. Cặp chưa chắc (VD web "White Blue" ↔ OMS "Glacier Blue") để anh/chị tự chọn.
3. Tab **Chưa ghép**: xem từng dòng, bấm **Ghép** ở gợi ý đúng, hoặc gõ SKU OMS rồi Ghép. Ghép sai → **Bỏ ghép**.
   Sản phẩm web không ghép thì OMS không đụng tới tồn kho của nó.

### Giá bán (tuỳ chọn, làm sau khi soát giá OMS)
- Giá bán khai trong OMS = **giá khách trả** trên web. Thấp hơn giá gốc web → thành giá khuyến mãi (giá gốc gạch ngang giữ
  nguyên như đặt trên web; Flash Sale vẫn tính % từ giá gốc này). Bằng/cao hơn giá gốc → thành giá thường, bỏ gạch ngang.
- Sản phẩm OMS chưa khai giá (0) → web giữ nguyên giá. Chỉ áp dụng cho sản phẩm đã ghép.
- Trước khi bật: trang Đồng bộ website → **Xem trước thay đổi giá** (dòng vàng = sẽ đổi, nhãn đỏ = khách trả cao hơn hiện tại).
  Sửa giá OMS cho đúng, rồi thêm `app.woo.price-sync=true` vào `/app/oms/config/application.properties` → `systemctl restart OMS`.

### 4. Tạo webhook trên web
WooCommerce → Cài đặt → Nâng cao → Webhooks → **Thêm webhook**, làm 2 cái:

| Tên | Trạng thái | Chủ đề | URL gửi | Bí mật |
|---|---|---|---|---|
| OMS đơn mới | Hoạt động | Đơn hàng đã tạo | `https://oms.mechkey.vn/api/v1/webhooks/woo` | giống `app.woo.webhook-secret` |
| OMS đơn cập nhật | Hoạt động | Đơn hàng đã cập nhật | như trên | như trên |

### 5. Bật đồng bộ
Sửa `app.woo.enabled=true` → `systemctl restart OMS`. Trang Đồng bộ website sẽ hiện "Đang bật".
Bấm **Đẩy toàn bộ tồn kho** một lần để web khớp số OMS ngay.

## Cảnh báo trên đơn (không chỉ báo chuông)
Khi web làm gì đó mà OMS không được tự xử lý, OMS **gắn nhãn đỏ lên chính đơn đó** (kèm 1 lần báo chuông):

| Nhãn | Khi nào | Làm gì |
|---|---|---|
| Web đã huỷ đơn / Web đã hoàn tiền / Web: thanh toán thất bại | Web huỷ/hoàn tiền mà đơn OMS đã đóng gói, đang giao hoặc đã giao | Chưa gửi → giữ hàng lại, huỷ đơn OMS. Đã gửi → liên hệ khách/vận chuyển, hàng về thì tạo phiếu Trả hàng |
| Web đã xoá đơn | Đơn bị đưa vào thùng rác trên web mà OMS còn giữ | Kiểm tra, khách không mua thì huỷ đơn OMS |
| Web đã sửa đơn sau đóng gói | Web đổi sản phẩm/tiền sau khi OMS đã đóng gói | So đơn web, chưa gửi thì sửa đơn OMS cho khớp |
| Đơn web cần kiểm tra | Đơn mới có sản phẩm chưa ghép (chưa trừ kho) hoặc tiền lệch web > 1.000đ | Ghép sản phẩm / trừ kho tay / kiểm tra tiền |
| Web đã sửa đơn, OMS chưa cập nhật | Thử cập nhật 10 lần không được | Xử lý rồi bấm "Nhập đơn web" ở trang Đồng bộ website |

Nhãn hiện ở:
- **Menu Đơn hàng**: số đỏ + mục **Đơn cần xử lý** (chỉ hiện khi có đơn).
- **Danh sách đơn**: tab **Cần xử lý**, nhãn đỏ dưới mã đơn và vạch đỏ đầu dòng.
- **Chi tiết đơn**: khung đỏ ở đầu trang, ghi rõ việc cần làm.
- **Trạm đóng gói**: nhãn đỏ trong danh sách đơn web chờ đóng gói. Mở đơn thì hiện hộp cảnh báo, bấm Hoàn tất thì hỏi lại.

Xử lý xong thì bấm **Đã xử lý** ở khung đỏ, có thể ghi chú cách xử lý. Lịch sử đơn ghi ai gỡ, lúc nào.
Đơn chuyển sang **Đã huỷ** hoặc **Hoàn trả** thì nhãn tự gỡ.

## Theo dõi hằng ngày
Trang **Đồng bộ website**:
- **Cần xử lý** (kèm chuông thông báo):
  - Đơn có **sản phẩm chưa ghép**: OMS vẫn nhận đơn (không lỡ đơn) nhưng dòng đó **không trừ kho** → ghép sản phẩm
    ở khung Ghép sản phẩm cho các đơn sau, và tự trừ kho tay cho đơn này nếu cần.
  - Đơn **không trừ kho được** (thiếu hàng, chưa nhập kho chi nhánh…): OMS để ở **Nháp** kèm lý do, sửa xong bấm xác nhận.
- **Gần đây**: các đơn đã nhập, bấm mã để mở.
- Đơn đã đóng gói / đang giao mà khách sửa trên web → OMS **không** tự sửa, chỉ ghi cảnh báo để người xử lý.
- Web sửa đơn mà OMS chưa cập nhật được (VD tăng số lượng quá tồn) → OMS giữ đơn cũ, **tự thử lại** mỗi lần quét;
  lỗi 10 lần liên tiếp thì thôi thử và báo chuông "đồng bộ lỗi nhiều lần" — xử lý xong bấm **Nhập đơn web** theo số đơn.
- Đơn bị xoá (thùng rác) trên web mà OMS còn giữ → báo chuông, OMS không tự huỷ.
- Sửa tay số tồn trên web (WP admin) → OMS **không** ghi đè ngay (chỉ đẩy khi kho OMS thay đổi); đêm 3h15 đối chiếu
  toàn bộ sẽ đưa web về số OMS. Muốn khớp ngay: bấm **Đẩy toàn bộ tồn kho & giá**.
- SKU: OMS chỉ điền khi web **đang trống** (kiểm tra lại ngay trên web trước khi ghi); bỏ ghép chỉ xoá SKU nếu web vẫn
  đúng SKU OMS đã điền. Mã vạch dùng chung cho nhiều phân loại OMS → không tự ghép.

## Tắt khẩn cấp
`app.woo.enabled=false` → `systemctl restart OMS`. Webhook vẫn gửi tới nhưng OMS bỏ qua; khi bật lại, OMS tự quét bù
đơn trong khoảng đã lỡ.
Khi đang tắt, nút **Nhận đơn ngay** / **Nhập đơn web** bị khoá (tránh đặt mốc nhận đơn quá sớm).
