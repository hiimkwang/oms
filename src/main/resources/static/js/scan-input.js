/* ============================================================
   Ô QUÉT MÃ chống bộ gõ tiếng Việt (Unikey/Telex: W->Ư, aa->â, s/f/r/x/j -> dấu thanh...).

   VÌ SAO KHÔNG CHỈ "GIẢI-TELEX" CHUỖI CUỐI CÙNG:
   Trong Telex, phím dấu được bấm ở CUỐI âm tiết, nên khi đảo ngược từ chuỗi ĐÃ GHÉP
   ta không còn biết phím dấu được bấm ở vị trí nào.
       Quét "WMSC" -> bộ gõ cho ra "ỨMC" -> giải-Telex ngây thơ trả về "WSMC" (SAI thứ tự).

   CÁCH LÀM Ở ĐÂY: theo dõi TỪNG THAY ĐỔI của ô input theo thời gian thực.
   Bộ gõ đặt dấu bằng cách xoá lùi vài ký tự rồi gõ lại; ta ghi nhớ các ký tự vừa bị xoá
   (cùng chuỗi phím gốc của chúng). Khi chúng được gõ lại, phím dấu MỚI phát hiện được
   xếp vào ĐÚNG chỗ — tức là SAU khi phần bị xoá đã phục hồi xong.
       "WMSC": ...ƯM -> (xoá) -> Ứ -> ỨM  ==> phục hồi "W","M" rồi mới thêm "S" -> "WMSC".
   Cách này không phụ thuộc thời gian nên đúng cho cả máy quét (gõ rất nhanh) lẫn gõ tay.

   KHI NÀO GHI GIÁ TRỊ ĐÃ DỰNG LẠI VÀO Ô: lúc Enter / rời ô (blur).
   KHÔNG ghi trong lúc đang gõ, vì ghi đè nội dung sẽ làm lệch bộ đếm xoá-lùi của bộ gõ.

   AN TOÀN CHO Ô TÌM KIẾM: nếu giá trị có KHOẢNG TRẮNG thì coi là chữ tự do (vd tên
   sản phẩm "Bàn phím AULA") và KHÔNG chuẩn hoá. Mã SKU/serial/vận đơn không có khoảng trắng.

   CÁCH DÙNG:
     class="js-scan"  hoặc  data-scan     -> bật chống bộ gõ
     data-scan-upper                      -> tự động IN HOA. CHỈ dùng cho ô mà dữ liệu thực tế
                                             LUÔN in hoa (mã vận đơn, barcode toàn số).
                                             KHÔNG dùng cho SKU/serial: chúng có hoa-thường lẫn
                                             lộn HỢP LỆ theo tên model (AULAF108Pro, W3Hi75YH...).
     data-scan-commit="enter"             -> chỉ chuẩn hoá khi Enter, không chuẩn hoá khi rời ô
   ============================================================ */
(function () {
  "use strict";

  var ACUTE = '́', GRAVE = '̀', HOOK = '̉', TILDE = '̃', DOT = '̣';
  var HORN = '̛', HAT = '̂', BREVE = '̆', STROKE = 'stroke';

  var TONE = {};
  TONE[ACUTE] = 's';  // sắc
  TONE[GRAVE] = 'f';  // huyền
  TONE[HOOK] = 'r';   // hỏi
  TONE[TILDE] = 'x';  // ngã
  TONE[DOT] = 'j';    // nặng

  // Tách 1 ký tự thành chữ gốc + danh sách dấu. Trả null nếu không phải chữ Latin có dấu.
  function decompose(ch) {
    if (ch === 'đ') return { base: 'd', marks: [STROKE] };
    if (ch === 'Đ') return { base: 'D', marks: [STROKE] };
    var nfd = ch.normalize('NFD');
    var base = nfd.charAt(0);
    if (!/[a-zA-Z]/.test(base)) return null;
    var marks = nfd.slice(1).split('');
    if (!marks.length) return null;
    return { base: base, marks: marks };
  }

  // Phím Telex tương ứng cho MỘT dấu, dựa trên chữ gốc.
  function markKey(mark, base) {
    if (TONE[mark]) return TONE[mark];
    if (mark === HORN) return 'w';    // ow -> ơ ; w -> ư
    if (mark === BREVE) return 'w';   // aw -> ă
    if (mark === HAT) return base;    // aa/ee/oo -> â/ê/ô
    if (mark === STROKE) return base; // dd -> đ
    return '';
  }

  // Chuỗi phím Telex để gõ ra ký tự này TỪ ĐẦU (dùng khi không có ký ức xoá-gõ-lại).
  function keysFor(ch) {
    if (ch.charCodeAt(0) < 128) return ch;
    var d = decompose(ch);
    if (!d) return ch;
    var base = d.base, lower = base.toLowerCase();
    var tone = '', mod = '', onlyW = false;
    for (var i = 0; i < d.marks.length; i++) {
      var m = d.marks[i];
      if (TONE[m]) tone = TONE[m];
      else if (m === HORN) { if (lower === 'u') onlyW = true; else mod = 'w'; }
      else if (m === BREVE) mod = 'w';
      else if (m === HAT) mod = base;
      else if (m === STROKE) mod = base;
    }
    var keys = onlyW ? 'w' : (base + mod); // ư chỉ cần phím W
    if (base === base.toUpperCase()) { keys = keys.toUpperCase(); tone = tone.toUpperCase(); }
    return keys + tone;
  }

  // Nếu `to` là `from` được THÊM dấu -> trả về phím của phần dấu thêm vào. Ngược lại null.
  function markDelta(from, to) {
    var a = decompose(from) || (/[a-zA-Z]/.test(from) ? { base: from, marks: [] } : null);
    var b = decompose(to);
    if (!a || !b || a.base !== b.base) return null;
    var rest = b.marks.slice();
    for (var i = 0; i < a.marks.length; i++) {
      var k = rest.indexOf(a.marks[i]);
      if (k === -1) return null; // `to` mất dấu mà `from` đang có -> không phải "thêm dấu"
      rest.splice(k, 1);
    }
    if (!rest.length) return null;
    var out = '';
    for (var j = 0; j < rest.length; j++) out += markKey(rest[j], a.base);
    if (!out) return null;
    return (a.base === a.base.toUpperCase()) ? out.toUpperCase() : out;
  }

  /* --- Bộ theo dõi: units[i] ứng với ký tự thứ i đang có trong ô --- */
  function newTracker() { return { units: [], undo: [], undoAt: -1, pending: '' }; }

  function trackerValue(t) {
    var s = '';
    for (var i = 0; i < t.units.length; i++) s += t.units[i].keys;
    return s + t.pending;
  }

  function rebuild(t, s) {
    t.units = [];
    for (var i = 0; i < s.length; i++) t.units.push({ ch: s.charAt(i), keys: keysFor(s.charAt(i)) });
    t.undo = []; t.undoAt = -1; t.pending = '';
  }

  // Phím dấu vừa phát hiện chỉ được "chốt" khi phần bị xoá đã phục hồi xong.
  function flushPending(t) {
    if (!t.pending || !t.units.length) return;
    t.units[t.units.length - 1].keys += t.pending;
    t.pending = '';
  }

  function applyDiff(t, prev, cur) {
    if (prev === cur) return;
    if (t.units.length !== prev.length) { rebuild(t, cur); return; } // mất đồng bộ -> dựng lại

    var maxP = Math.min(prev.length, cur.length), p = 0;
    while (p < maxP && prev.charAt(p) === cur.charAt(p)) p++;
    var s = 0;
    while (s < maxP - p && prev.charAt(prev.length - 1 - s) === cur.charAt(cur.length - 1 - s)) s++;

    var removed = prev.slice(p, prev.length - s);
    var added = cur.slice(p, cur.length - s);

    if (removed.length) {
      var gone = t.units.splice(p, removed.length);
      if (!t.undo.length) { t.undo = gone; t.undoAt = p; }
      else if (p + removed.length === t.undoAt) { t.undo = gone.concat(t.undo); t.undoAt = p; }
      else if (p === t.undoAt) { t.undo = t.undo.concat(gone); }
      else { t.undo = gone; t.undoAt = p; t.pending = ''; } // đoạn xoá không liền -> bỏ ký ức cũ
    }

    var at = p;
    for (var i = 0; i < added.length; i++) {
      var ch = added.charAt(i), unit = null;
      if (t.undo.length && at === t.undoAt) {
        var cand = t.undo[0];
        if (cand.ch === ch) {                       // gõ lại y nguyên ký tự vừa bị xoá
          unit = { ch: ch, keys: cand.keys };
          t.undo.shift(); t.undoAt = at + 1;
        } else {
          var delta = markDelta(cand.ch, ch);
          if (delta !== null) {                     // bộ gõ vừa THÊM dấu -> ghi nhận phím dấu
            unit = { ch: ch, keys: cand.keys };
            t.pending += delta;
            t.undo.shift(); t.undoAt = at + 1;
          } else {                                  // ký tự lạ -> ký ức xoá-gõ-lại không còn giá trị
            t.undo = []; t.undoAt = -1; flushPending(t);
          }
        }
      }
      if (!unit) unit = { ch: ch, keys: keysFor(ch) };
      t.units.splice(at, 0, unit);
      at++;
      if (!t.undo.length) flushPending(t);
    }
  }

  /* --- Gắn vào 1 input --- */
  function harden(el, onEnter) {
    if (!el || el.dataset.scanHardened) return;
    el.dataset.scanHardened = '1';
    el.setAttribute('autocomplete', 'off');
    el.setAttribute('autocorrect', 'off');
    el.setAttribute('autocapitalize', 'off');
    el.setAttribute('spellcheck', 'false');

    var t = newTracker();
    var prev = el.value || '';
    rebuild(t, prev);

    function sync() {
      var cur = el.value;
      if (cur === prev) return;
      applyDiff(t, prev, cur);
      prev = cur;
    }

    function resetTo(v) { prev = v; rebuild(t, v); }

    // Giá trị ASCII đã dựng lại. Trả null nếu không nên can thiệp.
    function normalized() {
      sync();
      var raw = el.value;
      if (!raw) return null;
      if (/\s/.test(raw)) return null;   // có khoảng trắng -> chữ tự do (tên SP...), để nguyên
      var v = trackerValue(t);
      if (el.hasAttribute('data-scan-upper')) v = v.toUpperCase();
      return v;
    }

    function commit() {
      var v = normalized();
      if (v === null || v === el.value) { if (v !== null) resetTo(v); return; }
      el.value = v;
      resetTo(v);                        // đặt lại TRƯỚC khi phát event để sync() không chạy lại
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
    }

    el.addEventListener('input', function (e) { if (!e.isComposing) sync(); });
    el.addEventListener('compositionend', sync);

    // Bắt ở pha CAPTURE để chuẩn hoá xong TRƯỚC khi handler Enter của trang đọc value.
    el.addEventListener('keydown', function (e) {
      if (e.key !== 'Enter') return;
      commit();
      if (typeof onEnter === 'function') { e.preventDefault(); onEnter(el.value, e); }
    }, true);

    if (el.getAttribute('data-scan-commit') !== 'enter') {
      el.addEventListener('blur', commit);
    }

    el._omsScan = { sync: sync, commit: commit, normalized: normalized };
  }

  /* --- Tự động áp cho cả input tạo động (giỏ hàng render lại...) --- */
  var SEL = 'input[data-scan], input.js-scan';

  function scan(root) {
    (root || document).querySelectorAll(SEL).forEach(function (el) { harden(el); });
  }

  function observe() {
    if (!window.MutationObserver) return;
    new MutationObserver(function (muts) {
      for (var i = 0; i < muts.length; i++) {
        var added = muts[i].addedNodes;
        for (var j = 0; j < added.length; j++) {
          var n = added[j];
          if (!n || n.nodeType !== 1) continue;
          if (n.matches && n.matches(SEL)) harden(n);
          if (n.querySelectorAll) scan(n);
        }
      }
    }).observe(document.documentElement, { childList: true, subtree: true });
  }

  function start() { scan(document); observe(); }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();

  // Giải-Telex một chuỗi rời (dùng cho dữ liệu dán vào / gọi từ ngoài). Không suy được thứ tự
  // phím dấu, nên chỉ dùng khi không có theo dõi thời gian thực.
  function deTelex(s) {
    if (!s) return s;
    var out = '';
    for (var i = 0; i < s.length; i++) {
      var ch = s.charAt(i);
      out += (ch.charCodeAt(0) < 128) ? ch : keysFor(ch);
    }
    return out;
  }

  // Giá trị đã chuẩn hoá của một ô đang được theo dõi (không ghi vào ô).
  function valueOf(el) {
    if (el && el._omsScan) { var v = el._omsScan.normalized(); if (v !== null) return v; }
    return el ? el.value : '';
  }

  window.OMSScan = { harden: harden, scan: scan, deTelex: deTelex, value: valueOf };
})();
