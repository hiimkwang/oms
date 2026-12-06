/* ============================================================
   Trạm đóng gói & quay video — chạy hoàn toàn ở trình duyệt máy client.
   - Camera quét MÃ VẬN ĐƠN (tự tạo đơn nháp trên OMS).
   - Máy quét USB quét SKU sản phẩm + serial -> thêm vào đơn.
   - Video ghép PiP, lưu thẳng vào thư mục trên máy (File System Access API).
   CSRF: layout.html đã tự chèn header cho mọi fetch.
   ============================================================ */
(function () {
  "use strict";
  const $ = id => document.getElementById(id);
  const API = "/api/v1/packing";

  const state = {
    running:false, recording:false, videoSaved:false,
    panoStream:null, qrStream:null, sameDevice:false,
    order:null,                 // {orderCode, trackingCode, referenceCode, editable}
                                // editable=false: đơn đã xác nhận (đơn website...) -> chỉ SOÁT hàng + quay video
    verified:{},                // chế độ soát: số chiếc đã quét theo SKU (không kèm serial)
    queuedOrder:null,           // đơn chờ mở ngay khi bật camera (?order=... / bấm đơn web khi chưa bật camera)
    awaiting:[],                // đơn website chờ đóng gói
    pending:null,               // {sku,name,price} đang chờ serial
    // Ghi 2 luồng RIÊNG: toàn cảnh (pano) + cam QR. Merge thành video thứ 3 làm ở trang chi tiết đơn.
    recorderPano:null, chunksPano:[], recorderQr:null, chunksQr:[],
    recStartTs:0, autoStopTimer:null,
    rafId:null, frames:0, fpsTs:0,
    scanBusy:false, frameCounter:0, lastBox:null, lastBoxTs:0,
    lastTracking:"", mime:"", ext:"webm", audioCtx:null, dirHandle:null,
    items:[],                   // dòng sản phẩm của đơn đang mở (để nhắc quét mã / serial)
    warnText:null, warnTimer:null,
    ddItems:[], ddIndex:-1, searchTimer:null, lastSearchQuery:""   // gợi ý sản phẩm khi gõ tay
  };

  /* ---------- ZXing (quét vận đơn qua camera) ---------- */
  let zxReader=null, nativeDetector=null;
  function initScanner(){
    if('BarcodeDetector' in window){
      try{ nativeDetector = new window.BarcodeDetector({formats:['code_128','qr_code','ean_13','code_39']}); }catch(e){ nativeDetector=null; }
    }
    if(!nativeDetector && window.ZXing){
      const hints = new Map();
      hints.set(ZXing.DecodeHintType.TRY_HARDER, true);
      hints.set(ZXing.DecodeHintType.POSSIBLE_FORMATS, [
        ZXing.BarcodeFormat.CODE_128, ZXing.BarcodeFormat.QR_CODE,
        ZXing.BarcodeFormat.EAN_13, ZXing.BarcodeFormat.CODE_39 ]);
      zxReader = new ZXing.MultiFormatReader();
      zxReader.setHints(hints);
    }
  }
  const scanCanvas = document.createElement('canvas');
  const scanCtx = scanCanvas.getContext('2d', {willReadFrequently:true});
  async function scanFromVideo(video, vw, vh){
    const sw = Math.min(640, vw), sh = Math.round(vh * sw / vw);
    if(sw<=0||sh<=0) return null;
    scanCanvas.width=sw; scanCanvas.height=sh;
    scanCtx.drawImage(video,0,0,sw,sh);
    if(nativeDetector){
      try{
        const codes = await nativeDetector.detect(scanCanvas);
        if(codes && codes.length){
          const c=codes[0], bb=c.boundingBox;
          return {text:c.rawValue, box:{x:bb.x,y:bb.y,w:bb.width,h:bb.height,sw,sh}};
        }
      }catch(e){}
      return null;
    }
    if(zxReader){
      try{
        const img=scanCtx.getImageData(0,0,sw,sh), d=img.data;
        const gray=new Uint8ClampedArray(sw*sh);
        for(let i=0,j=0;i<d.length;i+=4,j++) gray[j]=(d[i]*0.299+d[i+1]*0.587+d[i+2]*0.114)|0;
        const lum=new ZXing.RGBLuminanceSource(gray,sw,sh);
        const bmp=new ZXing.BinaryBitmap(new ZXing.HybridBinarizer(lum));
        const res=zxReader.decode(bmp);
        let box=null; const pts=res.getResultPoints&&res.getResultPoints();
        if(pts&&pts.length){let mnX=1e9,mnY=1e9,mxX=0,mxY=0;
          pts.forEach(p=>{const x=p.getX(),y=p.getY();if(x<mnX)mnX=x;if(y<mnY)mnY=y;if(x>mxX)mxX=x;if(y>mxY)mxY=y;});
          box={x:mnX,y:mnY,w:mxX-mnX,h:mxY-mnY,sw,sh};}
        return {text:res.getText(), box};
      }catch(e){}finally{ if(zxReader.reset) zxReader.reset(); }
    }
    return null;
  }

  /* ---------- Chẩn đoán + thiết bị ---------- */
  function diag(html){ $('diag').innerHTML += html + "\n"; }
  function diagReset(){ $('diag').innerHTML=""; }
  async function listDevices(){
    diagReset();
    diag("• Secure context: " + (window.isSecureContext?"<b>CÓ</b>":"<span class='bad'>KHÔNG</span>"));
    if(!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia){
      diag("<span class='bad'>• Trình duyệt không hỗ trợ camera. Dùng Chrome/Edge.</span>"); return;
    }
    let granted=false;
    try{ const t=await navigator.mediaDevices.getUserMedia({video:true}); t.getTracks().forEach(x=>x.stop()); granted=true;
      diag("• Cấp quyền camera: <b>OK</b>");
    }catch(e){
      diag("<span class='bad'>• getUserMedia: "+e.name+" — "+e.message+"</span>");
      if(e.name==='NotAllowedError') diag("  → Bị chặn. Mở Windows: Settings ▸ Privacy ▸ Camera, bật quyền cho trình duyệt.");
      else if(e.name==='NotFoundError') diag("  → Không thấy webcam. Cắm camera USB rồi thử lại.");
      else if(e.name==='NotReadableError') diag("  → Camera đang bị app khác chiếm (Zoom/Teams/GuardCam…).");
    }
    let devs=[];
    try{ devs=(await navigator.mediaDevices.enumerateDevices()).filter(d=>d.kind==='videoinput'); }catch(e){}
    diag("• Số camera: <b>"+devs.length+"</b>");
    const camPano=$('camPano'), camQr=$('camQr');
    camPano.innerHTML=''; camQr.innerHTML='';
    const none=document.createElement('option'); none.value=''; none.textContent='— Không dùng —';
    camQr.appendChild(none);
    devs.forEach((d,i)=>{
      const label=d.label||('Camera '+(i+1));
      const o1=document.createElement('option'); o1.value=d.deviceId; o1.textContent=label; camPano.appendChild(o1);
      const o2=document.createElement('option'); o2.value=d.deviceId; o2.textContent=label; camQr.appendChild(o2);
    });
    if(devs[0]) camPano.value=devs[0].deviceId;
    if(devs[1]) camQr.value=devs[1].deviceId;
    applySettings(); // khôi phục lựa chọn đã lưu (đè auto-select nếu thiết bị còn tồn tại)
    if(devs.length>0) diag(granted?"✅ Sẵn sàng.":"⚠ Bấm 'Cấp quyền' lần nữa.");
  }

  function parseRes(v){ const [w,h]=v.split('x').map(Number); return {w,h}; }
  function pickMime(){
    const c=[['video/mp4;codecs=h264,aac','mp4'],['video/mp4','mp4'],
      ['video/webm;codecs=vp9','webm'],['video/webm;codecs=vp8','webm'],['video/webm','webm']];
    for(const [m,ext] of c){ if(window.MediaRecorder && MediaRecorder.isTypeSupported(m)) return {mime:m,ext}; }
    return {mime:'',ext:'webm'};
  }

  /* ---------- Camera ---------- */
  const panoCanvas=$('panoCanvas'), pctx=panoCanvas.getContext('2d');
  const qrCanvas=$('qrCanvas'), qctx=qrCanvas.getContext('2d');
  const recCanvas=document.createElement('canvas'); const rctx=recCanvas.getContext('2d');
  let vPano, vQr;

  // Mở 1 camera theo deviceId
  function openStream(deviceId, res){
    return navigator.mediaDevices.getUserMedia({video:{deviceId:{exact:deviceId},width:{ideal:res.w},height:{ideal:res.h},frameRate:{ideal:30}},audio:false});
  }
  // Đợi tới khi <video> thực sự ra hình (videoWidth>0) hoặc hết thời gian
  function waitVideoReady(v, ms){
    return new Promise(resolve=>{
      if(v.videoWidth>0){ resolve(true); return; }
      let done=false;
      const finish=ok=>{ if(done) return; done=true;
        v.removeEventListener('loadedmetadata',onEvt); v.removeEventListener('playing',onEvt);
        clearInterval(t); clearTimeout(to); resolve(ok); };
      const onEvt=()=>{ if(v.videoWidth>0) finish(true); };
      v.addEventListener('loadedmetadata',onEvt); v.addEventListener('playing',onEvt);
      const t=setInterval(()=>{ if(v.videoWidth>0) finish(true); }, 50);
      const to=setTimeout(()=>finish(v.videoWidth>0), ms);
    });
  }
  // Gắn stream vào <video>, play (thử lại 1 lần nếu play lỗi), rồi đợi ra hình
  async function attachReady(v, stream, ms){
    v.srcObject=stream;
    try{ await v.play(); }catch(e){ try{ await v.play(); }catch(_){} }
    return waitVideoReady(v, ms);
  }

  async function startSystem(){
    // Chưa ghi được vào thư mục video thì KHÔNG cho chạy (trước đây lỗi ghi -> lặng lẽ "tải về" rồi vẫn báo đã lưu).
    // Kiểm tra NGAY đầu cú bấm: trình duyệt chỉ cho hỏi quyền thư mục trong lúc người dùng vừa bấm nút.
    if(!(await ensureFolderReady(true))) return;
    vPano=vPano||$('vPano'); vQr=vQr||$('vQr');
    const panoId=$('camPano').value, qrId=$('camQr').value;
    if(!panoId){ await listDevices(); if(!$('camPano').value){ diag("<span class='bad'>Chưa có camera để bắt đầu.</span>"); return; } }
    // Đọc lại id sau listDevices (phòng khi vừa auto-chọn thiết bị)
    const finalPanoId=$('camPano').value, finalQrId=$('camQr').value;
    const rp=parseRes($('resPano').value), rq=parseRes($('resQr').value);
    state.sameDevice = finalQrId && finalQrId===finalPanoId;
    try{
      // 1) Cam TOÀN CẢNH
      state.panoStream=await openStream(finalPanoId, rp);
      await attachReady(vPano, state.panoStream, 4000);

      // 2) Cam QR (nếu có, và khác thiết bị): đợi ra hình, THỬ LẠI 1 LẦN nếu chưa lên
      if(finalQrId && !state.sameDevice){
        state.qrStream=await openStream(finalQrId, rq);
        let ok=await attachReady(vQr, state.qrStream, 3000);
        if(!ok){
          // Warm-up chưa kịp -> đóng và mở lại 1 lần
          try{ state.qrStream.getTracks().forEach(t=>t.stop()); }catch(e){}
          await new Promise(r=>setTimeout(r,350));
          state.qrStream=await openStream(finalQrId, rq);
          ok=await attachReady(vQr, state.qrStream, 4000);
        }
        if(!ok){ diag("<span class='bad'>Cam QR chưa lên hình. Thử bấm 'Tắt camera' rồi 'Bắt đầu' lại.</span>"); }
      }
    }catch(e){ diag("<span class='bad'>Không mở được camera: "+e.message+"</span>"); return; }

    $('qrFloat').style.display=(finalQrId && !state.sameDevice)?'block':'none';
    const {mime,ext}=pickMime(); state.mime=mime; state.ext=ext;
    $('codecName').textContent=mime?mime.split(';')[0].replace('video/',''):'mặc định';

    state.running=true;
    setState('ready','SẴN SÀNG QUÉT VẬN ĐƠN');
    $('scanDot').className='eye live'; $('scanText').textContent='đang dò vận đơn…';
    $('startBtn').disabled=true; $('stopSysBtn').disabled=false;
    state.fpsTs=performance.now(); state.frames=0; state.lastFrameTs=performance.now();
    // Camera bị rút / mất kết nối giữa chừng -> báo ngay (đang quay thì coi là quay hỏng)
    [state.panoStream,state.qrStream].forEach(s=>{ if(s) s.getVideoTracks().forEach(t=>{ t.onended=()=>{
      if(!state.running) return;
      if(state.recording) recordingFailed('Camera bị ngắt kết nối (rút dây / camera tắt).');
      else { errBeep(); toast('Camera bị ngắt kết nối — bấm "Tắt camera" rồi "Bắt đầu hệ thống" lại.','err'); }
    }; }); });
    renderLoop();
    // Bật lại camera khi đơn đang mở mà chưa có video (vừa tắt camera do lỗi quay) -> quay lại đơn đó từ đầu
    if(state.order && !state.videoSaved && !state.unsaved && !state.recording){
      state.recFail=null; hideVideoAlert(); startRecording(); setState('rec','ĐANG GHI');
      toast('Đang quay lại đơn '+state.order.orderCode+' từ đầu — soát lại hàng trước camera.','ok');
      return;
    }
    // Đơn được chọn sẵn (mở từ trang chi tiết đơn / bấm đơn website trước khi bật camera) -> mở luôn
    if(state.queuedOrder && !state.order){
      const q=state.queuedOrder; state.queuedOrder=null;
      await resumeOrder(q, ''); return;
    }
    // Lần trước lỡ rời trang khi đang có đơn dở -> hỏi tiếp tục luôn
    const pend=loadPendingOrder();
    if(pend && !state.order){
      if(window.confirm('Đơn '+pend.orderCode+(pend.trackingCode?' (vận đơn '+pend.trackingCode+')':'')+' đang đóng gói dở từ lần trước.\n\nTIẾP TỤC đơn này?')) await resumeOrder(pend.orderCode, pend.trackingCode);
      else clearPendingOrder();
    }
  }

  async function stopSystem(){
    // TẮT CAMERA = chỉ DỪNG & LƯU video, KHÔNG hoàn tất đơn.
    // Đơn vẫn mở để nhập liệu tiếp; khi xong người dùng bấm "Hoàn tất đơn".
    let info=null, saveFailed=false;
    try{ info = await stopAndSaveVideo('stop'); }catch(e){ saveFailed=true; }   // lỗi đã hiện bảng đỏ, video giữ trong máy để lưu lại
    state.running=false;
    cancelAnimationFrame(state.rafId);
    [state.panoStream,state.qrStream].forEach(s=>{ if(s) s.getTracks().forEach(t=>t.stop()); });
    state.panoStream=state.qrStream=null;
    setState('idle','CHƯA KẾT NỐI');
    $('overlayStatus').textContent='Đã tắt camera';
    $('scanDot').className='eye'; $('scanText').textContent='đang tắt';
    $('startBtn').disabled=false; $('stopSysBtn').disabled=true;
    // Còn đơn đang mở -> vẫn cho quét sản phẩm / nhập người nhận / bấm Hoàn tất.
    const hasOrder=!!state.order;
    $('finishBtn').disabled=!hasOrder;
    $('skuInput').disabled=!hasOrder; $('serialInput').disabled=!hasOrder; $('saveRecipientBtn').disabled=!hasOrder;
    pctx.clearRect(0,0,panoCanvas.width,panoCanvas.height);
    $('qrFloat').style.display='none';
    if(hasOrder && !saveFailed){
      toast('Đã tắt camera'+(info?' & lưu video ('+info+')':'')+'. Bạn nhập liệu tiếp rồi bấm "Hoàn tất đơn".','ok');
      $('skuInput').focus();
    }
  }

  function fmtTime(d){const p=n=>String(n).padStart(2,'0');
    return `${p(d.getDate())}/${p(d.getMonth()+1)}/${d.getFullYear()} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;}

  function drawOverlay(ctx,w,h){
    // Chữ nhỏ hơn trước (h/24 -> h/34) để không chiếm khung hình
    const fs=Math.round(h/34);
    ctx.font=`bold ${fs}px Segoe UI,sans-serif`; ctx.textBaseline='top'; ctx.textAlign='left';
    ctx.lineWidth=Math.max(2,fs/8); ctx.strokeStyle='rgba(0,0,0,.7)';
    const t=fmtTime(new Date());
    ctx.strokeText(t,14,12); ctx.fillStyle='#ffe600'; ctx.fillText(t,14,12);
    if(state.recording && state.order){
      const o='ĐƠN: '+(state.order.trackingCode||state.order.referenceCode||state.order.orderCode);
      ctx.strokeText(o,14,12+fs*1.3); ctx.fillStyle='#ff5b5b'; ctx.fillText(o,14,12+fs*1.3);
      const r=Math.max(6,Math.round(fs*0.4));
      ctx.fillStyle='#ef4444'; ctx.beginPath(); ctx.arc(w-14-r,12+fs*0.55,r,0,7); ctx.fill();
      ctx.font=`bold ${Math.round(fs*0.8)}px sans-serif`; ctx.fillStyle='#fff';
      ctx.fillText('REC', w-14-r*2-6-ctx.measureText('REC').width, 12+fs*0.15);
    }
    // Sản phẩm + serial ĐÃ QUÉT: ghi ngay vào góc dưới-trái video (chữ nhỏ) để đối chiếu khi khiếu nại
    if(state.order && state.items && state.items.length){
      const f=Math.max(10,Math.round(h/44)); ctx.font=`${f}px Consolas,ui-monospace,monospace`;
      const MAX=6, items=state.items;
      const lines=items.slice(-MAX).map(it=>`${it.sku} x${it.quantity}${it.serialNumber?'  SN:'+it.serialNumber:''}`);
      if(items.length>MAX) lines.unshift(`… +${items.length-MAX} SP khác`);
      const lh=Math.round(f*1.3), pad=6;
      let bw=0; lines.forEach(l=>{ bw=Math.max(bw, ctx.measureText(l).width); });
      const bh=lines.length*lh+pad*2, by=h-bh-10;
      ctx.fillStyle='rgba(0,0,0,.55)'; ctx.fillRect(10, by, bw+pad*2, bh);
      ctx.fillStyle='#e2e8f0'; lines.forEach((l,i)=>ctx.fillText(l, 10+pad, by+pad+i*lh));
    }
    // Nhắc quét mã / serial: in vào video (giữa-trên, chữ nhỏ) để bằng chứng cho thấy lúc đó chưa quét đủ
    if(state.order && state.warnText){
      const tx='⚠ '+state.warnText, f=Math.round(fs*0.8);
      ctx.font=`bold ${f}px Segoe UI,sans-serif`;
      const bw=Math.min(w*0.55, ctx.measureText(tx).width+24), bh=Math.round(f*1.7);
      ctx.fillStyle='rgba(245,158,11,.9)'; ctx.fillRect((w-bw)/2, 10, bw, bh);
      ctx.fillStyle='#1f1300'; ctx.textBaseline='middle'; ctx.textAlign='center';
      ctx.fillText(tx, w/2, 10+bh/2, bw-16);
      ctx.textAlign='left'; ctx.textBaseline='top';
    }
  }
  function drawQrInto(ctx,cw,ch){
    if($('rotateQr').checked){ ctx.save(); ctx.translate(cw/2,ch/2); ctx.rotate(-Math.PI/2);
      ctx.drawImage(vQr,-ch/2,-cw/2,ch,cw); ctx.restore();
    } else ctx.drawImage(vQr,0,0,cw,ch);
  }

  function renderLoop(){
    if(!state.running) return;
    state.rafId=requestAnimationFrame(renderLoop);
    if(!vPano || vPano.videoWidth===0) return;
    const pw=vPano.videoWidth, ph=vPano.videoHeight;
    if(panoCanvas.width!==pw){ panoCanvas.width=pw; panoCanvas.height=ph; recCanvas.width=pw; recCanvas.height=ph; }
    pctx.drawImage(vPano,0,0,pw,ph); drawOverlay(pctx,pw,ph);
    if(vPano.currentTime!==state.lastCamTime){ state.lastCamTime=vPano.currentTime; state.lastFrameTs=performance.now(); }

    const useQr=state.qrStream && vQr.videoWidth>0;
    if(useQr){
      const rot=$('rotateQr').checked;
      const cw=rot?vQr.videoHeight:vQr.videoWidth, ch=rot?vQr.videoWidth:vQr.videoHeight;
      if(qrCanvas.width!==cw){qrCanvas.width=cw; qrCanvas.height=ch;}
      drawQrInto(qctx,cw,ch);
      if(state.lastBox && performance.now()-state.lastBoxTs<600){
        const b=state.lastBox;
        const vw=vQr.videoWidth, vh=vQr.videoHeight;
        const sxv=vw/b.sw, syv=vh/b.sh;                 // scan-space -> video-space
        const x0=b.x*sxv, y0=b.y*syv, x1=(b.x+b.w)*sxv, y1=(b.y+b.h)*syv;
        let rx,ry,rw,rh;
        if(rot){ rx=y0; ry=vw-x1; rw=y1-y0; rh=x1-x0; }  // video (px,py) -> canvas (py, vw-px)
        else { rx=x0; ry=y0; rw=x1-x0; rh=y1-y0; }
        qctx.strokeStyle='#22c55e'; qctx.lineWidth=Math.max(3,cw/200);
        qctx.strokeRect(rx,ry,rw,rh);
      }
    }
    // (Không còn ghi canvas ghép PiP tại đây: ta ghi thẳng 2 luồng panoCanvas + qrCanvas,
    //  và merge thành video thứ 3 ở trang chi tiết đơn khi cần.)
    state.frames++; const now=performance.now();
    if(now-state.fpsTs>=1000){ $('fps').textContent=state.frames; state.frames=0; state.fpsTs=now; }
    if(state.recording){ const s=Math.floor((Date.now()-state.recStartTs)/1000);
      $('recTime').textContent=`${String(Math.floor(s/60)).padStart(2,'0')}:${String(s%60).padStart(2,'0')}`; }

    state.frameCounter++;
    if(!state.scanBusy && state.frameCounter%6===0){
      const sv=useQr?vQr:vPano, svw=useQr?vQr.videoWidth:pw, svh=useQr?vQr.videoHeight:ph;
      state.scanBusy=true;
      scanFromVideo(sv,svw,svh).then(r=>{
        if(r&&r.text){ if(r.box){state.lastBox=r.box; state.lastBoxTs=performance.now();} onTrackingScanned(r.text.trim()); }
      }).finally(()=>{ state.scanBusy=false; });
    }
  }

  /* ---------- Quay video (2 luồng riêng: toàn cảnh + cam QR) ---------- */
  // NGUYÊN TẮC: video không ghi được / không lưu được thì PHẢI báo đỏ + chặn quét đơn tiếp,
  // tuyệt đối không lặng lẽ bỏ qua rồi báo "đã hoàn tất" (lỗi 18/11–02/12/2026: nhiều đơn không có video).
  const VIDEO_BITRATE = 6_000_000; // ~6 Mbps: nét hơn hẳn mức 4 Mbps cũ
  function newRecorder(canvasEl, chunksArr, isPano){
    const stream=canvasEl.captureStream(30);
    let rec;
    try{ rec=new MediaRecorder(stream, state.mime?{mimeType:state.mime,videoBitsPerSecond:VIDEO_BITRATE}:{videoBitsPerSecond:VIDEO_BITRATE}); }
    catch(e){ rec=new MediaRecorder(stream); }
    rec.ondataavailable=e=>{ if(e.data && e.data.size>0){ chunksArr.push(e.data); if(isPano) state.recBytes+=e.data.size; } };
    rec.onerror=e=>{ if(isPano) recordingFailed('Trình ghi video báo lỗi'+(e && e.error && e.error.name ? ' ('+e.error.name+')' : '')+'.'); };
    rec.start(1000);
    return rec;
  }
  function startRecording(){
    state.chunksPano=[]; state.chunksQr=[]; state.recBytes=0; state.recFail=null; state.stallWarned=false;
    try{
      state.recorderPano=newRecorder(panoCanvas, state.chunksPano, true);
      // Chỉ ghi cam QR riêng khi có camera QR thực sự đang chạy
      const useQr = state.qrStream && vQr && vQr.videoWidth>0;
      state.recorderQr = useQr ? newRecorder(qrCanvas, state.chunksQr, false) : null;
    }catch(e){
      state.recording=true; state.recStartTs=Date.now();   // để recordingFailed dọn dẹp như đang quay
      recordingFailed('Không bật được trình ghi video: '+(e && e.message || e));
      return;
    }
    state.recording=true; state.recStartTs=Date.now();
    clearInterval(state.recWatch); state.recWatch=setInterval(checkRecording, 2000);
    const sec=parseInt($('autoStop').value,10);
    if(sec>0){ clearTimeout(state.autoStopTimer);
      // Tự DỪNG QUAY (lưu video) sau N giây, KHÔNG tự hoàn tất đơn -> vẫn cho nhập liệu tiếp.
      state.autoStopTimer=setTimeout(()=>{ if(state.recording) stopAndSaveVideo('auto').then(info=>{
        if(state.order && info) toast('Đã tự dừng quay & lưu video ('+info+'). Bấm "Hoàn tất đơn" khi xong.','ok');
      }).catch(()=>{}); }, sec*1000); }
  }
  // Canh chừng lúc đang quay: không có dữ liệu -> hỏng (chặn); hình đứng -> cảnh báo to (video sẽ bị đứng hình đoạn đó)
  function checkRecording(){
    if(!state.recording){ clearInterval(state.recWatch); return; }
    if(state.panoStream && !state.panoStream.getVideoTracks().some(t=>t.readyState==='live')){
      recordingFailed('Camera toàn cảnh bị ngắt kết nối (rút dây / camera tắt / máy ngủ).');
      return;
    }
    if(Date.now()-state.recStartTs>6000 && !state.recBytes){
      recordingFailed('Đã quay 6 giây mà không có chút dữ liệu video nào (camera không ra hình, hoặc cửa sổ trạm bị thu nhỏ / che khuất).');
      return;
    }
    const stall=performance.now()-(state.lastFrameTs||0);
    if(stall>4000 && !state.stallWarned){
      state.stallWarned=true; errBeep();
      toast('⚠ Hình camera đang ĐỨNG (cửa sổ trạm bị thu nhỏ / chuyển tab?). Giữ trang đóng gói luôn hiện trên màn hình khi quay.','err');
    }else if(stall<1000){ state.stallWarned=false; }
  }
  function stopOne(rec, chunksArr){
    return new Promise(resolve=>{
      const done=()=>resolve(chunksArr.length ? new Blob(chunksArr,{type:state.mime||'video/webm'}) : null);
      if(!rec){ resolve(null); return; }
      if(rec.state==='inactive'){ done(); return; }
      rec.onstop=done;
      try{ rec.stop(); }catch(e){ done(); }
    });
  }
  // Trả về {pano:Blob|null, qr:Blob|null}
  async function stopRecording(){
    if(!state.recording){ return {pano:null, qr:null}; }
    state.recording=false; clearTimeout(state.autoStopTimer); clearInterval(state.recWatch);
    const [pano, qr] = await Promise.all([
      stopOne(state.recorderPano, state.chunksPano),
      stopOne(state.recorderQr, state.chunksQr)
    ]);
    state.recorderPano=state.recorderQr=null;
    return {pano, qr};
  }
  // Quay hỏng giữa chừng: dừng ghi, báo đỏ, chặn quét tiếp tới khi quay lại được (hoặc chủ động bỏ video đơn này)
  function recordingFailed(reason){
    if(state.recFail) return;
    state.recFail=reason;
    if(state.recording){ stopRecording().catch(()=>{}); }
    setState(state.running?'ready':'idle', 'LỖI QUAY VIDEO');
    showVideoAlert();
  }

  /* ---------- Lưu video vào thư mục máy ---------- */
  function folderErrorText(e){
    const n=e && e.name;
    if(n==='QuotaExceededError') return 'Ổ đĩa đã ĐẦY — xoá bớt video cũ hoặc chọn thư mục ở ổ khác.';
    if(n==='NotFoundError') return 'Thư mục lưu video đã bị xoá / đổi tên / rút ổ cắm ngoài — chọn lại thư mục.';
    if(n==='NotAllowedError' || n==='SecurityError') return 'Trình duyệt không cho ghi vào thư mục — bấm "Lưu lại" và chọn "Cho phép".';
    return (e && e.message) || String(e);
  }
  // Thư mục đã chọn + được phép ghi + ghi thử được. interactive=true: được hỏi quyền (chỉ gọi ngay trong cú bấm nút).
  async function ensureFolderReady(interactive){
    if(!window.showDirectoryPicker){ alert('Trình duyệt này không lưu được video vào thư mục. Hãy dùng Chrome hoặc Edge trên máy tính.'); return false; }
    if(!state.dirHandle){
      alert('Chưa chọn THƯ MỤC LƯU VIDEO.\n\nBấm "Chọn…" ở mục Thư mục lưu video (VD: D:\\VideoDongGoi) rồi bấm "Bắt đầu hệ thống" lại.');
      return false;
    }
    try{
      let perm=await state.dirHandle.queryPermission({mode:'readwrite'});
      if(perm!=='granted' && interactive) perm=await state.dirHandle.requestPermission({mode:'readwrite'});
      if(perm!=='granted') throw Object.assign(new Error('Chưa cho phép ghi vào thư mục "'+state.dirHandle.name+'".'), {name:'NotAllowedError'});
      // Ghi thử 1 tệp nhỏ rồi xoá: phát hiện ổ đầy / thư mục đã mất ngay từ đầu ca
      const fh=await state.dirHandle.getFileHandle('.kiem-tra-ghi.txt',{create:true});
      const w=await fh.createWritable(); await w.write('ok '+new Date().toISOString()); await w.close();
      try{ await state.dirHandle.removeEntry('.kiem-tra-ghi.txt'); }catch(_){}
      $('folderName').value=state.dirHandle.name+' ✔';
      return true;
    }catch(e){
      $('folderName').value=state.dirHandle.name+' ✖ chưa ghi được';
      alert('KHÔNG GHI ĐƯỢC VIDEO VÀO THƯ MỤC "'+state.dirHandle.name+'"\n\n'+folderErrorText(e)
        +'\n\nSửa xong rồi bấm "Bắt đầu hệ thống" lại (hoặc bấm "Chọn…" để chọn thư mục khác).');
      return false;
    }
  }
  // Ghi 1 video vào thư mục rồi ĐỌC LẠI kiểm tra đủ dung lượng. Lỗi -> ném lỗi (không còn tự "tải về" ngầm).
  async function saveVideoToFolder(blob, filename, interactive){
    if(!state.dirHandle) throw new Error('Chưa chọn thư mục lưu video.');
    let perm=await state.dirHandle.queryPermission({mode:'readwrite'});
    if(perm!=='granted' && interactive) perm=await state.dirHandle.requestPermission({mode:'readwrite'});
    if(perm!=='granted') throw Object.assign(new Error('Chưa cho phép ghi vào thư mục.'), {name:'NotAllowedError'});
    const fh=await state.dirHandle.getFileHandle(filename,{create:true});
    const w=await fh.createWritable(); await w.write(blob); await w.close();
    const f=await fh.getFile();
    if(f.size!==blob.size) throw new Error('Tệp '+filename+' ghi ra bị thiếu ('+f.size+'/'+blob.size+' byte) — ổ đĩa đầy?');
    return f.size;
  }
  function mb(n){ return (n/1048576).toFixed(1).replace('.',',')+' MB'; }
  /* ---------- API OMS ---------- */
  async function apiJSON(url, opts){
    const r=await fetch(url, Object.assign({headers:{'Content-Type':'application/json'}}, opts));
    if(!r.ok){ let msg='Lỗi '+r.status; try{const j=await r.json(); msg=j.message||j.error||msg;}catch(e){} throw new Error(msg); }
    return r.status===204?null:r.json();
  }

  const STATUS_VI={DRAFT:'Nháp',CREATED:'Khởi tạo',CONFIRMED:'Đã xác nhận',PROCESSING:'Đang xử lý',
    SHIPPING:'Đang giao',COMPLETED:'Hoàn thành',CANCELLED:'Đã hủy',RETURNED:'Hoàn trả'};

  async function onTrackingScanned(code){
    code=(code||'').trim();
    if(!code || code.length<5) return;
    if(state.order && code===state.order.trackingCode) return;   // đang đóng chính đơn này
    if(code===state.lastTracking) return;                        // đã xử lý/cảnh báo mã này rồi -> bỏ qua (chống loop)
    if(state.pendingTrack===code) return;
    state.pendingTrack=code;
    await startTrackingFlow(code, true);
    state.pendingTrack=null;
  }

  // Luồng xử lý 1 mã vận đơn (dùng cho cả camera lẫn nút Tạo đơn / nhập tay)
  async function startTrackingFlow(code, fromCamera){
    code=(code||'').trim(); if(code.length<3) return;
    if(state.order && code===state.order.trackingCode) return;
    if(videoBlocked()){ state.lastTracking=code; errBeep(); showVideoAlert(); return; }   // video lỗi -> không nhận đơn mới
    if(!state.running){ toast('Hãy bấm "Bắt đầu hệ thống" (bật camera) trước khi tạo đơn.','err'); return; }
    // 0. Đang mở đơn đã xác nhận (đơn website) chưa có vận đơn -> GẮN vận đơn vào đơn này, không tạo đơn mới
    if(state.order && !state.order.editable && !state.order.trackingCode){
      // Camera có thể đọc nhầm mã vạch hộp / QR serial trước tem vận đơn -> hỏi lại (mã gắn rồi không đổi được)
      if(fromCamera && !window.confirm('Camera đọc được mã: '+code+'\n\nĐây có phải MÃ VẬN ĐƠN của đơn '
          +(state.order.referenceCode||state.order.orderCode)+' không?\n(Bấm Huỷ nếu là mã sản phẩm / serial)')){
        state.lastTracking=code; $('skuInput').focus(); return;
      }
      try{
        const data=await apiJSON(API+'/orders/'+encodeURIComponent(state.order.orderCode)+'/tracking',
          {method:'PUT',body:JSON.stringify({trackingCode:code})});
        state.order.trackingCode=code; state.lastTracking=code; savePendingOrder();
        $('trackingInput').value=code; if(fromCamera) beep();
        toast('Đã gắn vận đơn '+code+' vào đơn '+data.orderCode,'ok');
      }catch(e){ state.lastTracking=code; errBeep(); toast('Không gắn được vận đơn: '+e.message,'err'); }
      return;
    }
    // 1. Kiểm tra vận đơn đã có đơn chưa
    let ex=null;
    try{ ex=await apiJSON(API+'/orders/by-tracking/'+encodeURIComponent(code)); }catch(e){}
    if(ex && ex.exists){
      // Đơn đã xác nhận (đơn website đã gắn vận đơn, đơn bán tại màn Bán hàng...) -> mở để soát & quay video
      if(['CONFIRMED','PROCESSING','SHIPPING','COMPLETED'].includes(ex.status) && !state.order
         && window.confirm('Vận đơn '+code+' thuộc đơn '+ex.orderCode+' ('+(STATUS_VI[ex.status]||ex.status)+').\n\nMỞ ĐƠN NÀY để soát hàng & quay video?')){
        await resumeOrder(ex.orderCode, code); return;
      }
      // Đơn NHÁP dở dang (lỡ bấm Back / tải lại trang) -> cho TIẾP TỤC thay vì bắt làm lại từ đầu
      if(ex.status==='DRAFT' && !state.order
         && window.confirm('Vận đơn '+code+' đã có đơn nháp '+ex.orderCode+' CHƯA HOÀN TẤT.\n\nTIẾP TỤC đóng gói đơn này? (video sẽ quay mới từ bây giờ)')){
        await resumeOrder(ex.orderCode, code); return;
      }
      // ĐÃ CÓ ĐƠN -> chỉ cảnh báo MỘT LẦN, KHÔNG tạo/không quay/không điền
      state.lastTracking=code;   // nhớ mã đã cảnh báo -> chống bắn toast liên tục
      errBeep();
      $('trackingInput').value=code;
      const lbl=STATUS_VI[ex.status]||ex.status||'';
      const link=$('openOrderLink'); link.href='/ui/orders/detail/'+ex.orderCode; link.classList.remove('d-none');
      $('orderCodeBox').textContent=ex.orderCode;
      toast('Vận đơn này đã có đơn '+ex.orderCode+' ('+lbl+') — bấm "Mở đơn" để xem, KHÔNG tạo lại.','err');
      return;
    }
    // 2. Chưa có đơn
    if(fromCamera && !$('autoCreate').checked){   // camera quét nhưng tắt tự tạo -> chỉ điền, chờ bấm nút
      state.lastTracking=code; $('trackingInput').value=code;
      toast('Đã quét vận đơn '+code+' — bấm "Tạo đơn"'); return;
    }
    // Còn đơn website chờ đóng gói -> hỏi lại trước khi tạo đơn nháp mới (tránh 1 đơn web thành 2 đơn OMS)
    const waitingWeb=state.awaiting.filter(a=>!state.order || a.orderCode!==state.order.orderCode);
    if(waitingWeb.length && !window.confirm('Vận đơn '+code+' chưa có đơn trên OMS.\n\nĐang có '+waitingWeb.length
        +' đơn WEBSITE chờ đóng gói. Nếu đây là đơn website: bấm Huỷ, chọn đơn ở danh sách bên phải rồi quét lại vận đơn.\n\nBấm OK để TẠO ĐƠN NHÁP MỚI.')){
      state.lastTracking=code; return;
    }
    if(fromCamera) beep();
    if(state.order){                           // đóng đơn đang dở trước khi mở đơn mới
      const done=await finishOrder();
      if(!done){ state.lastTracking=code; toast('Đơn hiện tại chưa hoàn tất nên chưa mở vận đơn '+code+'. Quét đủ rồi bấm "Hoàn tất đơn".','err'); return; }
    }
    $('trackingInput').value=code;
    await createDraft(code);
  }

  // Thông tin đơn nhập ở trạm đóng gói: mã đơn sàn / nguồn đơn / chi nhánh
  function orderInfoPayload(){
    const ref=($('pkReference')&&$('pkReference').value||'').trim();
    const ch=$('pkChannel')?$('pkChannel').value:'';
    const br=$('pkBranch')?$('pkBranch').value:'';
    return { referenceCode: ref||null, salesChannelCode: ch||null, branchId: br?Number(br):null };
  }

  async function createDraft(trackingCode){
    try{
      const data=await apiJSON(API+'/orders',{method:'POST',body:JSON.stringify(Object.assign({trackingCode}, orderInfoPayload()))});
      state.order={orderCode:data.orderCode, trackingCode:trackingCode, editable:true};
      state.verified={};
      state.videoSaved=false;   // đơn mới -> cho phép lưu video mới
      state.lastTracking=trackingCode;
      savePendingOrder(); armBackTrap();
      $('orderCodeBox').textContent=data.orderCode;
      $('trackingInput').value=trackingCode||'';
      const link=$('openOrderLink'); link.href='/ui/orders/detail/'+data.orderCode; link.classList.remove('d-none');
      setState('rec','ĐANG GHI');
      $('skuInput').disabled=false; $('serialInput').disabled=false; $('finishBtn').disabled=false; $('saveRecipientBtn').disabled=false;
      renderItems(data);
      startWarnTimer();
      if(state.running && !state.recording) startRecording();
      toast('Đã tạo đơn '+data.orderCode+' • đang ghi hình','ok');
      $('skuInput').focus();
    }catch(e){ toast('Không tạo được đơn: '+e.message,'err'); }
  }

  // Dừng quay + lưu video cho đơn hiện tại (KHÔNG đóng đơn). Đã lưu rồi thì bỏ qua.
  // Trả về chuỗi mô tả video đã lưu; LỖI thì hiện bảng đỏ (video giữ trong máy để lưu lại) rồi ném lỗi cho nơi gọi dừng lại.
  // after: 'finish' (đang Hoàn tất đơn -> lưu lại được thì tự hoàn tất tiếp) | 'stop' | 'auto'
  async function stopAndSaveVideo(after){
    if(!state.order || state.videoSaved){ return null; }
    if(state.unsaved){ state.unsaved.after=after||state.unsaved.after; showVideoAlert(); throw new Error('Video đơn trước chưa lưu được'); }
    if(state.recFail){
      if(after==='stop'){ return null; }            // tắt camera để bật lại: không có gì để lưu
      showVideoAlert(); throw new Error(state.recFail);
    }
    const order=state.order;
    const wasRecording=state.recording;
    const {pano, qr}=await stopRecording();
    $('recTime').textContent='00:00';
    if(!wasRecording){
      if(after==='stop') return null;
      state.recFail='Đơn này CHƯA ĐƯỢC QUAY (camera chưa bật hoặc đã tắt trước khi quay).';
      showVideoAlert(); throw new Error(state.recFail);
    }
    if(!pano || !pano.size){
      state.recFail='Video quay ra bị TRỐNG (camera không ra hình, hoặc cửa sổ trạm bị thu nhỏ / che khuất khi quay).';
      showVideoAlert(); throw new Error(state.recFail);
    }
    const base=(order.trackingCode||order.orderCode).replace(/[^\w.-]/g,'_')+'_'+order.orderCode;
    state.unsaved={ orderCode:order.orderCode, pano, qr: (qr && qr.size) ? qr : null,
      panoName: base+'_pano.'+state.ext, qrName: (qr && qr.size) ? base+'_qr.'+state.ext : null,
      ext: state.ext, panoDone:false, qrDone:false, posted:false, after: after||null };
    return persistUnsaved(false);
  }

  // Ghi các tệp còn thiếu + báo OMS. Thành công -> xoá trạng thái chờ; lỗi -> bảng đỏ + ném lỗi.
  async function persistUnsaved(interactive){
    const u=state.unsaved; if(!u) return null;
    try{
      let size=0;
      if(!u.panoDone){ size+=await saveVideoToFolder(u.pano, u.panoName, interactive); u.panoDone=true; }
      if(u.qr && !u.qrDone){ size+=await saveVideoToFolder(u.qr, u.qrName, interactive); u.qrDone=true; }
      if(!u.posted){
        const meta={ v:2, dir:u.dir || state.dirHandle.name, pano:u.panoName, qr:u.qrName, ext:u.ext };
        try{ await apiJSON(API+'/orders/'+encodeURIComponent(u.orderCode)+'/video',{method:'POST',body:JSON.stringify({videoPath:JSON.stringify(meta)})}); }
        catch(e){ throw new Error('Video đã nằm trong thư mục nhưng OMS chưa ghi nhận ('+e.message+'). Kiểm tra mạng / đăng nhập lại rồi bấm "Lưu lại".'); }
        u.posted=true;
      }
      state.unsaved=null; state.videoSaved=true; hideVideoAlert();
      const info=[u.panoName&&'toàn cảnh', u.qrName&&'cam QR'].filter(Boolean).join(' + ')
        + (size ? ' • '+mb(size) : '') + ' → '+(u.dir || state.dirHandle.name);
      return info;
    }catch(e){
      u.error=folderErrorText(e);
      setState(state.running?'ready':'idle','CHƯA LƯU ĐƯỢC VIDEO');
      errBeep(); showVideoAlert();
      throw e;
    }
  }

  /* ---------- Bảng đỏ báo lỗi video (chặn quét đơn mới tới khi xử lý xong) ---------- */
  function videoBlocked(){ return !!(state.unsaved || state.recFail); }
  function hideVideoAlert(){ const el=$('pkVideoAlert'); if(el) el.remove(); }
  function showVideoAlert(){
    hideVideoAlert();
    const u=state.unsaved, fail=state.recFail;
    if(!u && !fail) return;
    const el=document.createElement('div'); el.id='pkVideoAlert';
    el.style.cssText='position:fixed;inset:0;z-index:3000;background:rgba(127,29,29,.55);display:flex;align-items:center;justify-content:center;padding:16px';
    const title=u ? 'CHƯA LƯU ĐƯỢC VIDEO — đơn '+esc(u.orderCode) : 'KHÔNG QUAY ĐƯỢC VIDEO'+(state.order?' — đơn '+esc(state.order.orderCode):'');
    const why=u ? esc(u.error||'Lỗi không rõ') : esc(fail);
    const btns=u
      ? `<button class="btn btn-danger fw-bold" data-act="retry"><i class="bi bi-arrow-repeat me-1"></i>Lưu lại</button>
         <button class="btn btn-outline-danger" data-act="pick">Chọn thư mục khác rồi lưu</button>
         <button class="btn btn-outline-secondary" data-act="download">Tải về máy (Downloads)</button>
         <button class="btn btn-link text-secondary" data-act="drop">Bỏ video này</button>`
      : `<button class="btn btn-danger fw-bold" data-act="rerecord"><i class="bi bi-record-circle me-1"></i>Quay lại từ đầu</button>
         ${state.order ? '<button class="btn btn-link text-secondary" data-act="skip">Hoàn tất đơn KHÔNG có video</button>' : ''}`;
    el.innerHTML=`<div style="background:#fff;border-radius:14px;max-width:640px;width:100%;border-top:8px solid #dc2626;box-shadow:0 20px 60px rgba(0,0,0,.35)">
      <div class="p-4">
        <div class="d-flex gap-3 align-items-start">
          <i class="bi bi-camera-video-off-fill text-danger" style="font-size:2.4rem;line-height:1"></i>
          <div class="flex-grow-1">
            <div class="fw-bold text-danger fs-5">${title}</div>
            <div class="mt-2">${why}</div>
            <div class="small text-muted mt-2">Trạm sẽ <b>không nhận đơn mới</b> cho tới khi lỗi này được xử lý.</div>
          </div>
        </div>
        <div class="d-flex flex-wrap gap-2 justify-content-end mt-4">${btns}</div>
      </div></div>`;
    el.addEventListener('click', ev=>{ const b=ev.target.closest('[data-act]'); if(b) onVideoAlertAction(b.dataset.act, b); });
    document.body.appendChild(el);
  }
  async function onVideoAlertAction(act, btn){
    const u=state.unsaved;
    if(act==='retry' || act==='pick'){
      if(!u) return;
      if(act==='pick'){
        try{ const h=await window.showDirectoryPicker({mode:'readwrite', startIn:'documents'});
          state.dirHandle=h; $('folderName').value=h.name; await idbSet('dirHandle',h);
          u.panoDone=false; u.qrDone=false; u.posted=false; u.dir=null;   // ghi lại toàn bộ vào thư mục mới
        }catch(e){ if(e && e.name==='AbortError') return; u.error=folderErrorText(e); showVideoAlert(); return; }
      }
      btn.disabled=true;
      try{ const info=await persistUnsaved(true); toast('Đã lưu video đơn '+u.orderCode+' ('+info+')','ok'); afterVideoResolved(u.after); }
      catch(e){ /* bảng đỏ đã hiện lại với lý do mới */ }
      return;
    }
    if(act==='download'){
      if(!u) return;
      // Bấm tay -> trình duyệt cho tải. Không kiểm tra được tệp trong Downloads nên ghi rõ thư mục "Downloads".
      [[u.pano,u.panoName],[u.qr,u.qrName]].forEach(([b,n])=>{ if(!b) return;
        const url=URL.createObjectURL(b); const a=document.createElement('a'); a.href=url; a.download=n;
        document.body.appendChild(a); a.click(); a.remove(); setTimeout(()=>URL.revokeObjectURL(url),60000); });
      u.panoDone=true; u.qrDone=true; u.dir='Downloads';
      try{ const info=await persistUnsaved(false); toast('Đã tải video về Downloads — nhớ chép vào thư mục video ('+info+')','ok');
        setTimeout(()=>afterVideoResolved(u.after), 1200); }   // chờ trình duyệt nhận lượt tải rồi mới hiện hộp xác nhận Hoàn tất
      catch(e){}
      return;
    }
    if(act==='drop'){
      if(!u || !window.confirm('BỎ video đơn '+u.orderCode+'?\n\nĐơn này sẽ KHÔNG có video đóng gói (không có bằng chứng khi khách khiếu nại).')) return;
      state.unsaved=null; state.videoSaved=true; hideVideoAlert();
      toast('Đã bỏ video đơn '+u.orderCode+' — đơn này không có video.','err');
      afterVideoResolved(u.after);
      return;
    }
    if(act==='rerecord'){
      if(!state.running || !state.panoStream || !state.panoStream.getVideoTracks().some(t=>t.readyState==='live')){
        alert('Camera đang tắt / mất kết nối.\n\nBấm "Tắt camera" rồi "Bắt đầu hệ thống" lại — đơn đang mở sẽ được quay lại từ đầu.');
        state.recFail=null; hideVideoAlert(); if(state.order) state.videoSaved=false;
        return;
      }
      state.recFail=null; hideVideoAlert();
      if(state.order){ state.videoSaved=false; startRecording(); setState('rec','ĐANG GHI'); toast('Đang quay lại đơn '+state.order.orderCode+' từ đầu — soát lại hàng trước camera.','ok'); }
      else setState('ready','SẴN SÀNG QUÉT VẬN ĐƠN');
      return;
    }
    if(act==='skip'){
      if(!state.order || !window.confirm('Hoàn tất đơn '+state.order.orderCode+' mà KHÔNG có video đóng gói?\n\nKhông có bằng chứng nếu khách khiếu nại thiếu / sai hàng.')) return;
      state.recFail=null; state.videoSaved=true; hideVideoAlert();
      finishOrder();
    }
  }
  function afterVideoResolved(after){
    if(after==='finish' && state.order) finishOrder();
  }

  // HOÀN TẤT ĐƠN: lưu người nhận + đảm bảo video đã lưu, rồi đóng đơn & reset panel.
  // Trả về true nếu đơn đã được đóng, false nếu người dùng huỷ (còn thiếu quét)
  async function finishOrder(){
    if(!state.order){ return true; }
    if(videoBlocked()){ errBeep(); showVideoAlert(); return false; }   // video đơn này / đơn trước đang lỗi
    // Chặn quên quét: đơn chưa có sản phẩm / còn thiếu serial -> hỏi lại trước khi đóng
    const warn=scanWarningText();
    if(warn && !window.confirm('⚠ '+warn.text+'\n\nBạn vẫn muốn HOÀN TẤT đơn này?')){ $('skuInput').focus(); return false; }
    if(state.order.webAlert && !window.confirm('⚠ Cảnh báo từ website: '+state.order.webAlert
        +'\n\nBạn vẫn muốn HOÀN TẤT đơn này (lưu video, chờ gửi)?')){ $('skuInput').focus(); return false; }
    // Flush ô đang gõ (vd giá vừa sửa) để lưu trước khi hoàn tất
    if(document.activeElement && document.activeElement.blur) document.activeElement.blur();
    // Tự lưu thông tin khách nếu người dùng đã nhập mà chưa bấm Lưu
    const nm=$('recipientName').value.trim(), ph=$('recipientPhone').value.trim(), ad=$('recipientAddr').value.trim();
    // Luôn lưu (kèm mã đơn sàn/nguồn/chi nhánh) để không sót thông tin đơn dù chưa nhập người nhận.
    // Đơn đã xác nhận (đơn website) thì KHÔNG ghi: thông tin khách/nguồn đơn đã có sẵn từ web.
    if(state.order.editable!==false){
      try{ await apiJSON(API+'/orders/'+state.order.orderCode+'/recipient',
        {method:'PUT',body:JSON.stringify(Object.assign({recipientName:nm,recipientPhone:ph,shippingAddress:ad}, orderInfoPayload()))}); }catch(e){}
    }
    // Nếu vẫn đang quay (chưa bấm Tắt camera) thì dừng & lưu video luôn; nếu đã lưu trước đó thì bỏ qua.
    let savedInfo=null;
    try{ savedInfo=await stopAndSaveVideo('finish'); }
    catch(e){ return false; }   // chưa lưu được video -> KHÔNG đóng đơn; bảng đỏ đã hiện (Lưu lại xong sẽ tự hoàn tất)
    const order=state.order; state.order=null; state.pending=null; state.videoSaved=false; $('pendingBox').style.display='none';
    if(state.running){ setState('ready','SẴN SÀNG QUÉT VẬN ĐƠN'); }
    $('skuInput').disabled=true; $('serialInput').disabled=true; $('finishBtn').disabled=true; $('saveRecipientBtn').disabled=true;
    $('recTime').textContent='00:00';
    stopWarnTimer();
    resetOrderPanel();
    clearPendingOrder(); disarmBackTrap();
    state.verified={}; setReadOnlyMode(false);
    toast('Đã hoàn tất đơn '+order.orderCode+(savedInfo?' • video: '+savedInfo:''),'ok');
    loadAwaiting();
    return true;
  }

  /* ---------- Quét sản phẩm + serial ---------- */
  async function onSkuScanned(sku){
    sku=(sku||'').trim(); if(!sku) return;
    if(!state.order){ toast('Chưa có đơn. Hãy quét vận đơn trước.','err'); errBeep(); return; }
    if(videoBlocked()){ errBeep(); showVideoAlert(); return; }   // đang không quay được -> soát hàng lúc này không có bằng chứng
    // Có khoảng trắng = chữ tự do (tên sản phẩm) -> không phải mã, chuyển sang tìm kiếm gợi ý
    if(/\s/.test(sku)){ await searchProducts(sku); return; }
    if($('requireSerial').checked){
      // tra cứu để hiển thị tên, chờ serial
      try{
        const v=await apiJSON(API+'/lookup/'+encodeURIComponent(sku));
        if(state.order.editable===false && !(state.items||[]).some(it=>it.sku===v.sku)){
          errBeep(); toast('Sản phẩm '+v.name+' ('+v.sku+') KHÔNG có trong đơn này — kiểm tra lại hàng!','err');
          $('skuInput').select(); return;
        }
        state.pending={sku:v.sku, name:v.name, price:v.price};
        $('pendingBox').style.display='block';
        $('pendingBox').innerHTML='⏳ Chờ serial cho: <b>'+esc(v.name)+'</b> ('+esc(v.sku)+'). Quét serial hoặc bấm Enter ở ô serial để bỏ qua.';
        beep(); $('skuInput').value=''; $('serialInput').focus();
        updateScanWarning();
      }catch(e){
        // Đơn soát: mã quét vào ô sản phẩm không phải mã hàng -> có thể là SERIAL quét nhầm ô
        const only=state.order.editable===false ? onlySkuMissingSerial() : null;
        if(only && window.confirm('Mã "'+sku+'" không phải mã sản phẩm.\n\nGhi mã này là SERIAL cho:\n'+itemName(only)+' ?')){
          if(await verifyItem(only, sku)){ toast('Đã ghi serial '+sku+' cho '+itemName(only),'ok'); $('skuInput').value=''; }
          $('skuInput').focus(); updateScanWarning(); return;
        }
        errBeep(); $('pendingBox').style.display='block';
        $('pendingBox').innerHTML='<span class="text-danger">✗ '+esc(e.message)+'</span> — thử gõ tên sản phẩm để chọn từ gợi ý.';
        await searchProducts(sku);   // mã lạ / barcode lỗi -> gợi ý theo tên/SKU gần giống
      }
    }else{
      const ok=state.order.editable===false ? await verifyItem(sku, null) : await addItem(sku, null);
      if(ok){ $('skuInput').value=''; $('skuInput').focus(); }
      else if(state.order.editable!==false){ await searchProducts(sku); }
      else { $('skuInput').select(); }
    }
  }
  // CHẾ ĐỘ SOÁT (đơn đã xác nhận): đối chiếu sản phẩm quét được với đơn, có serial thì ghi vào dòng sản phẩm
  async function verifyItem(code, serialNumber){
    try{
      const v=await apiJSON(API+'/lookup/'+encodeURIComponent(code));   // quét barcode cũng ra đúng SKU chuẩn
      const data=await apiJSON(API+'/orders/'+encodeURIComponent(state.order.orderCode)+'/verify',
        {method:'POST',body:JSON.stringify({sku:v.sku, serialNumber})});
      state.items=data.items||[];
      if(!serialNumber){
        const n=(state.verified[v.sku]||0)+1, need=unitsNeed(v.sku);
        if(n>need){ state.verified[v.sku]=need; renderItems(data); errBeep();
          toast(v.name+' đã soát đủ số lượng trong đơn — kiểm tra có bỏ THỪA hàng không!','err'); return true; }
        state.verified[v.sku]=n;
      }
      renderItems(data); beep(); return true;
    }catch(e){ errBeep(); toast(e.message,'err'); return false; }
  }
  // Số chiếc (chưa có serial) của 1 SKU trong đơn
  function unitsNeed(sku){ return (state.items||[]).filter(it=>it.sku===sku && !it.serialNumber).reduce((s,it)=>s+(it.quantity||0),0); }
  function lineVerified(it){ return !!it.serialNumber || !!it.custom || (state.verified[it.sku]||0) >= unitsNeed(it.sku); }
  // SKU duy nhất trong đơn còn thiếu serial -> quét serial thẳng được, khỏi quét mã hộp trước
  function onlySkuMissingSerial(){
    const skus=[...new Set((state.items||[]).filter(it=>it.sku && !it.custom && !it.serialNumber).map(it=>it.sku))];
    return skus.length===1 ? skus[0] : null;
  }
  function itemName(sku){ const it=(state.items||[]).find(x=>x.sku===sku); return it ? it.productName : sku; }
  // Ghi serial cho đơn soát khi chưa quét mã sản phẩm: đơn chỉ còn 1 loại thiếu serial thì ghi luôn, không thì báo rõ
  async function serialWithoutProduct(serial){
    const sku=onlySkuMissingSerial();
    if(sku){
      const ok=await verifyItem(sku, serial);
      if(ok) toast('Đã ghi serial '+serial+' cho '+itemName(sku),'ok');
      return ok;
    }
    errBeep();
    const real=(state.items||[]).filter(it=>it.sku && !it.custom);
    toast(!real.length ? 'Đơn không có sản phẩm nào quét được (sản phẩm web chưa ghép) — bấm "Sửa SP" để chọn đúng sản phẩm và ghi serial'
        : real.some(it=>!it.serialNumber) ? 'Đơn có nhiều loại sản phẩm chưa có serial — quét MÃ SẢN PHẨM (barcode hộp) trước, rồi quét serial'
        : 'Các sản phẩm trong đơn đã có đủ serial. Cần đổi serial thì bấm "Sửa SP".','err');
    return false;
  }
  async function onSerialScanned(serial){
    serial=(serial||'').trim();
    if(!state.pending){
      if(!serial){ $('skuInput').focus(); return; }
      if(!state.order){ errBeep(); toast('Chưa có đơn. Hãy quét vận đơn trước.','err'); $('serialInput').value=''; return; }
      if(videoBlocked()){ errBeep(); showVideoAlert(); return; }
      let ok;
      if(state.order.editable===false) ok=await serialWithoutProduct(serial);
      else { errBeep(); toast('Quét MÃ SẢN PHẨM (barcode hộp) trước, rồi mới quét serial','err'); ok=false; }
      if(ok){ $('serialInput').value=''; $('skuInput').focus(); } else $('serialInput').select();
      updateScanWarning(); return;
    }
    const sku=state.pending.sku;
    state.pending=null; $('pendingBox').style.display='none';
    if(state.order && state.order.editable===false) await verifyItem(sku, serial||null);
    else await addItem(sku, serial||null);
    $('serialInput').value=''; $('skuInput').value=''; $('skuInput').focus();
    updateScanWarning();
  }
  // Trả về true nếu thêm thành công (để ô quét biết có nên gợi ý tìm kiếm thay thế không)
  async function addItem(sku, serialNumber){
    try{
      const data=await apiJSON(API+'/orders/'+state.order.orderCode+'/items',
        {method:'POST',body:JSON.stringify({sku, serialNumber, quantity:1})});
      renderItems(data); beep(); return true;
    }catch(e){ errBeep(); toast('Không thêm được sản phẩm: '+e.message,'err'); return false; }
  }

  function fmtInt(n){ return Number(n||0).toLocaleString('vi-VN'); }
  function renderItems(data){
    const body=$('itemsBody');
    state.items=(data && data.items) ? data.items : [];
    const needSn=$('requireSerial').checked;
    const ro=!!(state.order && state.order.editable===false);   // đơn đã xác nhận: chỉ soát, không sửa giá/xoá dòng
    if(!data.items || data.items.length===0){
      body.innerHTML='<div class="pk-empty"><i class="bi bi-inbox"></i>Chưa có sản phẩm — quét mã để thêm</div>';
    }else if(ro){
      body.innerHTML=data.items.map(it=>{
        const okLine=lineVerified(it);
        const sn=it.serialNumber ? esc(it.serialNumber) : it.custom ? '— không quét' : (okLine ? '✓ đã soát' : (needSn ? '⚠ thiếu serial' : 'chưa soát'));
        return `<div class="pk-item${okLine ? '' : ' no-sn'}" data-id="${it.id}">
          <span class="nm">${esc(it.productName)}</span>
          <span class="qty">${it.quantity}</span>
          <span class="sn">${sn}</span>
          <span class="text-end small">${fmtInt(it.unitPrice)}</span>
          <span></span>
        </div>`; }).join('');
    }else{
      body.innerHTML=data.items.map(it=>`<div class="pk-item${needSn && !it.serialNumber ? ' no-sn' : ''}" data-id="${it.id}">
        <span class="nm">${esc(it.productName)}</span>
        <span class="qty">${it.quantity}</span>
        <span class="sn" title="${needSn && !it.serialNumber ? 'Chưa quét serial' : ''}">${esc(it.serialNumber||(needSn?'⚠ thiếu':'—'))}</span>
        <input class="pk-price-in" type="text" inputmode="numeric" data-id="${it.id}" value="${fmtInt(it.unitPrice)}" title="Sửa đơn giá (Enter)">
        <button class="pk-del" data-id="${it.id}" title="Xoá dòng">&times;</button>
      </div>`).join('');
    }
    $('totalBox').textContent=vnd(data.totalAmount);
    updateScanWarning();
  }
  async function updateItemPrice(id, val){
    if(!state.order || !id) return;
    const price=parseInt(String(val).replace(/[^\d]/g,''))||0;
    try{ const data=await apiJSON(API+'/orders/'+state.order.orderCode+'/items/'+id,{method:'PUT',body:JSON.stringify({unitPrice:price})}); renderItems(data); }
    catch(e){ toast('Không sửa được giá: '+e.message,'err'); }
  }
  async function removeItemLine(id){
    if(!state.order || !id) return;
    try{ const data=await apiJSON(API+'/orders/'+state.order.orderCode+'/items/'+id,{method:'DELETE'}); renderItems(data); beep(); }
    catch(e){ toast('Không xoá được dòng: '+e.message,'err'); }
  }

  async function saveRecipient(){
    if(!state.order) return;
    try{
      const data=await apiJSON(API+'/orders/'+state.order.orderCode+'/recipient',{method:'PUT',body:JSON.stringify(Object.assign({
        recipientName:$('recipientName').value, recipientPhone:$('recipientPhone').value,
        shippingAddress:$('recipientAddr').value }, orderInfoPayload()))});
      toast('Đã lưu thông tin khách.','ok'); renderItems(data);
    }catch(e){ toast('Lỗi lưu người nhận: '+e.message,'err'); }
  }

  /* ---------- Tiếp tục đơn dở dang + chặn rời trang khi đang đóng gói ---------- */
  const PEND_KEY='pk-pending-order';
  function savePendingOrder(){ try{ sessionStorage.setItem(PEND_KEY, JSON.stringify(state.order||null)); }catch(e){} }
  function loadPendingOrder(){ try{ const o=JSON.parse(sessionStorage.getItem(PEND_KEY)||'null'); return o&&o.orderCode?o:null; }catch(e){ return null; } }
  function clearPendingOrder(){ try{ sessionStorage.removeItem(PEND_KEY); }catch(e){} }

  // Nạp lại đơn nháp từ OMS rồi tiếp tục quét / quay như đơn mới (video quay mới từ lúc này)
  async function resumeOrder(orderCode, trackingCode){
    try{
      const data=await apiJSON(API+'/orders/'+encodeURIComponent(orderCode));
      const editable=data.editable!==false;
      state.order={orderCode:data.orderCode, trackingCode:trackingCode||data.trackingCode||'',
        referenceCode:data.referenceCode||'', editable, webAlert:data.webAlert||'', webAlertDetail:data.webAlertDetail||''};
      state.verified={};
      state.videoSaved=false; state.lastTracking=state.order.trackingCode;
      savePendingOrder(); armBackTrap();
      $('orderCodeBox').textContent=data.orderCode; $('trackingInput').value=state.order.trackingCode;
      const link=$('openOrderLink'); link.href='/ui/orders/detail/'+data.orderCode; link.classList.remove('d-none');
      setState('rec','ĐANG GHI');
      $('skuInput').disabled=false; $('serialInput').disabled=false; $('finishBtn').disabled=false; $('saveRecipientBtn').disabled=false;
      setReadOnlyMode(!editable, data);
      if(data.webAlert){
        $('orderCodeBox').insertAdjacentHTML('beforeend',' <span class="pk-alert-tag">⚠ '+esc(data.webAlert)+'</span>');
        window.alert('⚠ ĐƠN NÀY CÓ CẢNH BÁO TỪ WEBSITE\n\n'+data.webAlert+(data.webAlertDetail?'\n\n'+data.webAlertDetail:'')
          +'\n\nKiểm tra kỹ trước khi đóng gói / gửi hàng.');
      }
      renderItems(data); startWarnTimer(); renderAwaiting();
      if(state.running && !state.recording) startRecording();
      if(editable){
        toast('Tiếp tục đơn '+data.orderCode+' ('+(data.items||[]).length+' SP đã quét) • đang ghi hình','ok');
      }else{
        toast('Đang soát đơn '+(data.referenceCode||data.orderCode)+' • quét '+(state.order.trackingCode?'sản phẩm':'VẬN ĐƠN rồi sản phẩm')+' • đang ghi hình','ok');
      }
      $('skuInput').focus();
    }catch(e){ clearPendingOrder(); toast('Không nạp được đơn: '+e.message,'err'); }
  }

  // Đơn đã xác nhận: khoá phần sửa thông tin khách / nguồn đơn (đã có sẵn), hiện thông tin để đối chiếu
  function setReadOnlyMode(ro, data){
    ['recipientName','recipientPhone','recipientAddr','pkReference'].forEach(id=>{ const el=$(id); if(el) el.readOnly=ro; });
    ['pkChannel','pkBranch'].forEach(id=>{ const el=$(id); if(el) el.disabled=ro; });
    const ed=$('editOrderLink');
    if(ed){ ed.classList.toggle('d-none', !ro); if(ro && data) ed.href='/ui/orders/detail/'+encodeURIComponent(data.orderCode)+'?edit=1'; }
    if(ro){
      $('saveRecipientBtn').disabled=true;
      $('recipientName').value=(data&&data.customerName)||'';
      $('recipientPhone').value='';
      $('recipientAddr').value=(data&&data.shippingAddress)||'';
      if($('pkReference')) $('pkReference').value=(data&&data.referenceCode)||'';
      const cod=data&&Number(data.codAmount||0);
      $('orderCodeBox').innerHTML=esc(data.orderCode)+' <span class="pk-verify-tag">SOÁT ĐƠN'+payLabel(cod, data.paymentStatus, true)+'</span>';
    }
  }

  // Nhãn thanh toán: COD -> thu hộ; đã trả -> Đã TT/CK; chuyển khoản chưa nhận tiền -> CHƯA THANH TOÁN (đỏ, đừng gửi vội)
  function payLabel(cod, paymentStatus, prefixDot){
    let s;
    if(cod>0) s='COD '+vnd(cod);
    else if(paymentStatus==='PAID') s='Đã TT/CK';
    else s='<b class="text-danger">CHƯA THANH TOÁN</b>';
    return (prefixDot?' • ':'')+s;
  }

  /* ---------- Đơn website chờ đóng gói ---------- */
  async function loadAwaiting(){
    try{ state.awaiting=await apiJSON(API+'/awaiting')||[]; }catch(e){ state.awaiting=[]; }
    renderAwaiting();
  }
  function renderAwaiting(){
    const box=$('webList'); if(!box) return;
    $('webCount').textContent=state.awaiting.length;
    if(!state.awaiting.length){ box.innerHTML='<span class="text-muted">Không có đơn website nào đang chờ.</span>'; return; }
    box.innerHTML=state.awaiting.map(a=>{
      const active=state.order && state.order.orderCode===a.orderCode;
      const cod=Number(a.codAmount||0);
      const st=(a.status==='DRAFT' ? ' • <span class="text-danger">Nháp (thiếu hàng?)</span>' : '')
        + (a.webAlert ? ' <span class="pk-alert-tag">⚠ '+esc(a.webAlert)+'</span>' : '');
      return `<button type="button" class="pk-web-item${active?' active':''}" data-code="${esc(a.orderCode)}">
        <span class="r1"><span>${esc(a.referenceCode||a.orderCode)}${st}</span><span>${payLabel(cod, a.paymentStatus, false)}</span></span>
        <span class="r2 d-block">${esc(a.customerName||'')} — ${esc((a.items||[]).join(', '))}</span></button>`;
    }).join('');
  }
  async function openWebOrder(code){
    if(state.order && state.order.orderCode===code) return;
    if(videoBlocked()){ errBeep(); showVideoAlert(); return; }
    if(!state.running){
      state.queuedOrder=code;
      toast('Bấm "Bắt đầu hệ thống" để bật camera — đơn '+code+' sẽ mở ngay.','ok');
      $('startBtn').focus(); return;
    }
    if(state.order){ const done=await finishOrder(); if(!done) return; }
    await resumeOrder(code, '');
  }

  // CHẶN NÚT BACK khi đang có đơn dở: đẩy 1 mục "bẫy" vào lịch sử trình duyệt; bấm Back (chuột/phím/Alt+←)
  // chỉ nhảy về mục bẫy -> ta đẩy lại ngay và hiện hộp xác nhận TRONG TRANG. Trang không bị unload
  // nên camera + video vẫn quay bình thường. Chỉ khi bấm "Thoát" (hoặc Enter) mới thực sự rời trang.
  function armBackTrap(){ if(state.trapArmed) return; state.trapArmed=true; try{ history.pushState({pkTrap:1},''); }catch(e){} }
  function disarmBackTrap(){
    if(!state.trapArmed) return; state.trapArmed=false;
    try{ if(history.state && history.state.pkTrap) history.back(); }catch(e){}   // gỡ mục bẫy, popstate sẽ bị bỏ qua vì trapArmed=false
  }
  let leaveTarget=null;   // {type:'back'} | {type:'href', href}
  function showLeaveBox(target){
    leaveTarget=target;
    let box=$('pkLeaveBox');
    if(!box){
      box=document.createElement('div'); box.id='pkLeaveBox'; box.className='pk-leave';
      box.innerHTML='<div class="pk-leave-card">'
        +'<div class="t"><i class="bi bi-exclamation-triangle-fill"></i> Đơn đang đóng gói chưa hoàn tất</div>'
        +'<div class="m" id="pkLeaveMsg"></div>'
        +'<div class="b"><button type="button" class="btn btn-light border px-3" id="pkLeaveStay">Ở lại, quay tiếp <small class="text-muted">(Esc)</small></button>'
        +'<button type="button" class="btn btn-danger px-3" id="pkLeaveGo">Thoát trang <small>(Enter)</small></button></div></div>';
      document.body.appendChild(box);
      $('pkLeaveStay').onclick=hideLeaveBox;
      $('pkLeaveGo').onclick=doLeave;
      box.addEventListener('keydown', e=>{ if(e.key==='Escape'){ e.preventDefault(); hideLeaveBox(); } });
    }
    $('pkLeaveMsg').textContent='Đơn '+(state.order?state.order.orderCode:'')+' đang quay video. Rời trang sẽ MẤT video đang quay (sản phẩm đã quét vẫn lưu trên đơn, có thể tiếp tục sau).';
    box.style.display='flex'; $('pkLeaveGo').focus();
  }
  function hideLeaveBox(){ const b=$('pkLeaveBox'); if(b) b.style.display='none'; leaveTarget=null; $('skuInput').focus(); }
  function doLeave(){
    const t=leaveTarget; hideLeaveBox(); state.leaveOk=true; state.trapArmed=false;
    if(t && t.type==='href') location.href=t.href;
    else history.go(-2);   // -1 là mục bẫy (đã được đẩy lại sau popstate), -2 mới là trang trước
  }
  function bindLeaveGuard(){
    window.addEventListener('popstate', ()=>{
      if(state.order && state.trapArmed){ try{ history.pushState({pkTrap:1},''); }catch(e){} showLeaveBox({type:'back'}); }
    });
    // Link menu / link trong trang -> cùng hộp xác nhận (không dùng confirm() của trình duyệt)
    document.addEventListener('click', e=>{
      const a=e.target.closest && e.target.closest('a[href]');
      if(!a || !state.order || state.leaveOk) return;
      const href=a.getAttribute('href')||'';
      if(!href || href.startsWith('#') || href.startsWith('javascript') || a.target==='_blank') return;
      // Tải tệp (video tải về máy) không phải rời trang -> KHÔNG chặn (trước đây chặn nhầm khiến video "tải về" không bao giờ tới máy)
      if(a.hasAttribute('download') || href.startsWith('blob:')) return;
      e.preventDefault(); e.stopPropagation();
      showLeaveBox({type:'href', href:a.href});
    }, true);
    // Đóng tab / tải lại / gõ URL khác: trình duyệt không cho tự vẽ hộp riêng, chỉ có hộp chuẩn của trình duyệt
    window.addEventListener('beforeunload', e=>{
      if(!state.order || state.leaveOk) return;
      e.preventDefault(); e.returnValue='Đơn đang đóng gói chưa hoàn tất.'; return e.returnValue;
    });
  }

  /* ---------- Nhắc quét mã / serial (cảnh báo đè lên khung hình + bíp định kỳ) ---------- */
  function scanWarningText(){
    if(!state.order) return null;
    const items=state.items||[];
    if(items.length===0) return {text:'CHƯA QUÉT MÃ SẢN PHẨM', danger:true};
    if(state.pending) return {text:'CHƯA QUÉT SERIAL: '+state.pending.name, danger:false};
    if(state.order.editable===false){
      if(!state.order.trackingCode) return {text:'CHƯA QUÉT MÃ VẬN ĐƠN', danger:true};
      const miss=items.filter(it=>!lineVerified(it));
      if(!miss.length) return null;
      let names=miss.map(it=>it.productName).join(', ');
      if(names.length>70) names=names.slice(0,70)+'…';
      return {text:($('requireSerial').checked?'CHƯA QUÉT SERIAL':'CHƯA SOÁT ĐỦ HÀNG')+' ('+miss.length+' SP): '+names, danger:false};
    }
    if($('requireSerial').checked){
      const miss=items.filter(it=>!it.serialNumber);
      if(miss.length){
        let names=miss.map(it=>it.productName).join(', ');
        if(names.length>70) names=names.slice(0,70)+'…';
        return {text:'CHƯA QUÉT SERIAL ('+miss.length+' SP): '+names, danger:false};
      }
    }
    return null;
  }
  function updateScanWarning(){
    const w=scanWarningText(); const el=$('scanWarn'); if(!el) return;
    if(!w){ el.style.display='none'; state.warnText=null; return; }
    el.style.display='flex'; el.classList.toggle('danger', !!w.danger);
    $('scanWarnText').textContent=w.text; state.warnText=w.text;
  }
  // Mỗi 20s còn thiếu thì bíp 2 tiếng nhắc (tôn trọng công tắc Âm báo)
  function startWarnTimer(){
    stopWarnTimer();
    state.warnTimer=setInterval(()=>{ if(state.order && state.warnText && $('beepOn').checked){ tone(900,0.1); setTimeout(()=>tone(900,0.1),170); } }, 20000);
  }
  function stopWarnTimer(){ if(state.warnTimer){ clearInterval(state.warnTimer); state.warnTimer=null; } updateScanWarning(); }

  /* ---------- Gõ tay tìm sản phẩm (SP chưa có barcode / barcode lỗi) ---------- */
  function hideDropdown(){ const d=$('skuDropdown'); if(d){ d.style.display='none'; d.innerHTML=''; } state.ddItems=[]; state.ddIndex=-1; }
  function renderDropdown(list){
    const d=$('skuDropdown'); if(!d) return;
    state.ddItems=list; state.ddIndex=list.length?0:-1;
    if(!list.length){ d.innerHTML='<div class="pk-dd-empty">Không tìm thấy sản phẩm phù hợp</div>'; d.style.display='block'; return; }
    d.innerHTML=list.map((v,i)=>`<div class="pk-dd-item${i===0?' active':''}" data-i="${i}">
      ${v.imageUrl?`<img src="${esc(v.imageUrl)}" alt="">`:'<span class="ph"><i class="bi bi-box-seam"></i></span>'}
      <span class="tx"><span class="nm d-block">${esc(v.name)}</span><span class="sk">${esc(v.sku)}</span></span>
      <span class="pr">${vnd(v.price)}<small>Tồn: ${fmtInt(v.stock)}</small></span></div>`).join('');
    d.style.display='block';
  }
  function highlightDd(i){
    const d=$('skuDropdown'); if(!d) return; state.ddIndex=i;
    d.querySelectorAll('.pk-dd-item').forEach((el,k)=>el.classList.toggle('active',k===i));
    const el=d.querySelector('.pk-dd-item.active'); if(el&&el.scrollIntoView) el.scrollIntoView({block:'nearest'});
  }
  async function searchProducts(q){
    q=(q||'').trim();
    if(q.length<2){ hideDropdown(); return; }
    state.lastSearchQuery=q;
    try{
      const list=await apiJSON(API+'/search?keyword='+encodeURIComponent(q));
      if(state.lastSearchQuery!==q) return;   // đã gõ tiếp -> bỏ kết quả cũ
      renderDropdown(list||[]);
    }catch(e){ hideDropdown(); }
  }
  function pickDropdown(i){
    const v=state.ddItems[i]; if(!v) return;
    hideDropdown(); $('skuInput').value='';
    onSkuScanned(v.sku);
  }
  // Enter ở ô SKU: đang mở gợi ý -> chọn dòng khớp SKU gõ vào hoặc dòng đang chọn; không thì tra mã như quét
  async function onSkuEnter(v){
    clearTimeout(state.searchTimer);
    const open=$('skuDropdown').style.display==='block' && state.ddItems.length;
    if(open){
      const typed=(v||'').trim().toLowerCase();
      const exact=state.ddItems.findIndex(it=>(it.sku||'').toLowerCase()===typed);
      pickDropdown(exact>=0?exact:Math.max(0,state.ddIndex)); return;
    }
    hideDropdown();
    await onSkuScanned(v);
  }

  /* ---------- Lưu/khôi phục cấu hình (localStorage) ---------- */
  const PK_KEYS=['camPano','camQr','resPano','resQr','autoStop','rotateQr','mergePip','beepOn','autoCreate','requireSerial','pkChannel','pkBranch'];
  function saveSettings(){
    const o={};
    PK_KEYS.forEach(id=>{ const el=$(id); if(!el) return; o[id]=(el.type==='checkbox')?el.checked:el.value; });
    try{ localStorage.setItem('pk-settings', JSON.stringify(o)); }catch(e){}
  }
  function applySettings(){
    let o={}; try{ o=JSON.parse(localStorage.getItem('pk-settings')||'{}'); }catch(e){}
    PK_KEYS.forEach(id=>{ if(!(id in o)) return; const el=$(id); if(!el) return;
      if(el.type==='checkbox'){ el.checked=!!o[id]; }
      else if(el.tagName==='SELECT'){ if([...el.options].some(op=>op.value===o[id])) el.value=o[id]; }
      else { el.value=o[id]; }
    });
  }
  function bindSettingsPersist(){ PK_KEYS.forEach(id=>{ const el=$(id); if(el) el.addEventListener('change', saveSettings); }); }

  /* ---------- Thư mục lưu (IndexedDB) ---------- */
  function idb(){ return new Promise((res,rej)=>{ const r=indexedDB.open('pk-store',1);
    r.onupgradeneeded=()=>r.result.createObjectStore('kv'); r.onsuccess=()=>res(r.result); r.onerror=()=>rej(r.error); }); }
  async function idbSet(k,v){ const db=await idb(); return new Promise((res,rej)=>{const tx=db.transaction('kv','readwrite');
    tx.objectStore('kv').put(v,k); tx.oncomplete=()=>res(); tx.onerror=()=>rej(tx.error); }); }
  async function idbGet(k){ const db=await idb(); return new Promise((res,rej)=>{const tx=db.transaction('kv','readonly');
    const rq=tx.objectStore('kv').get(k); rq.onsuccess=()=>res(rq.result); rq.onerror=()=>rej(rq.error); }); }

  async function pickFolder(){
    if(!window.showDirectoryPicker){ alert('Trình duyệt này không lưu được video vào thư mục. Hãy dùng Chrome hoặc Edge trên máy tính.'); return; }
    try{
      const h=await window.showDirectoryPicker({mode:'readwrite', startIn:'documents'});
      state.dirHandle=h; $('folderName').value=h.name;
      await idbSet('dirHandle',h);
      if(await ensureFolderReady(true)) toast('Đã chọn thư mục lưu video: '+h.name+' (ghi thử thành công)','ok');
    }catch(e){
      if(e && e.name==='AbortError') return; // người dùng bấm Hủy
      alert('Không chọn được thư mục này (trình duyệt chặn ổ đĩa gốc và thư mục hệ thống như C:\\, Windows, Program Files).\n'
        +'Hãy tạo một thư mục thường, ví dụ: Documents\\VideoDongGoi hoặc D:\\VideoDongGoi, rồi chọn nó.');
    }
  }
  async function restoreFolder(){
    try{ const h=await idbGet('dirHandle');
      if(h){ state.dirHandle=h; $('folderName').value=h.name+' (kiểm tra khi Bắt đầu)'; }
    }catch(e){}
  }

  /* ---------- Tiện ích ---------- */
  function esc(s){ return (s==null?'':String(s)).replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])); }
  function vnd(n){ n=Number(n||0); return n.toLocaleString('vi-VN')+'₫'; }

  // Máy trạng thái: 'idle' | 'ready' | 'rec'
  function setState(kind, text){
    const map={idle:'is-idle',ready:'is-ready',rec:'is-rec'};
    const el=$('sysStatus'); el.className='pk-state '+(map[kind]||'is-idle');
    el.innerHTML='<span class="d"></span>'+esc(text);
    if($('overlayStatus')) $('overlayStatus').textContent=text;
    const badge=$('overlayBadge'); if(badge) badge.classList.toggle('is-rec', kind==='rec');
    const v=$('pkVideo'); if(v) v.classList.toggle('recording', kind==='rec');
  }
  function toast(msg, kind){
    const wrap=$('pkToasts'); if(!wrap){ console.log('[packing]',msg); return; }
    const t=document.createElement('div'); t.className='pk-toast '+(kind||'');
    const ic=kind==='ok'?'bi-check-circle-fill':(kind==='err'?'bi-exclamation-triangle-fill':'bi-info-circle-fill');
    t.innerHTML='<i class="bi '+ic+'"></i><span></span>'; t.querySelector('span').textContent=msg;
    wrap.appendChild(t);
    setTimeout(()=>{ t.style.transition='opacity .3s'; t.style.opacity='0'; setTimeout(()=>t.remove(),300); }, 3800);
  }
  function resetOrderPanel(){
    $('trackingInput').value=''; $('orderCodeBox').textContent='chưa có';
    $('recipientName').value=''; $('recipientPhone').value=''; $('recipientAddr').value='';
    if($('pkReference')) $('pkReference').value=''; // mã đơn sàn theo từng đơn -> xóa; nguồn/chi nhánh giữ nguyên
    $('pendingBox').style.display='none'; state.pending=null;
    renderItems({items:[],totalAmount:0});
    $('openOrderLink').classList.add('d-none');
    if($('editOrderLink')) $('editOrderLink').classList.add('d-none');
  }
  // Quay lại trạm sau khi sửa đơn ở tab khác -> nạp lại sản phẩm/serial của đơn đang soát
  async function refreshReadOnlyItems(){
    if(!state.order || state.order.editable!==false || state.refreshing) return;
    state.refreshing=true;
    try{
      const code=state.order.orderCode;
      const data=await apiJSON(API+'/orders/'+encodeURIComponent(code));
      if(state.order && state.order.orderCode===code){
        const before=JSON.stringify((state.items||[]).map(it=>[it.sku,it.quantity,it.serialNumber]));
        const after=JSON.stringify((data.items||[]).map(it=>[it.sku,it.quantity,it.serialNumber]));
        renderItems(data);
        if(before!==after) toast('Đơn vừa được sửa — đã cập nhật danh sách sản phẩm','ok');
      }
    }catch(e){} finally{ state.refreshing=false; }
  }
  function beep(){ if(!$('beepOn').checked) return; tone(1800,0.12); }
  function errBeep(){ tone(380,0.22); }
  function tone(freq,dur){ try{ state.audioCtx=state.audioCtx||new (window.AudioContext||window.webkitAudioContext)();
    const ac=state.audioCtx,o=ac.createOscillator(),g=ac.createGain(); o.type='sine'; o.frequency.value=freq;
    o.connect(g); g.connect(ac.destination); g.gain.setValueAtTime(0.25,ac.currentTime);
    g.gain.exponentialRampToValueAtTime(0.0001,ac.currentTime+dur); o.start(); o.stop(ac.currentTime+dur);}catch(e){} }

  /* ---------- Đọc phím VẬT LÝ để chống bộ gõ tiếng Việt (Telex biến W->Ư...) ---------- */
  // Máy quét mã (DS4308...) gõ như bàn phím; nếu bật bộ gõ TV, ký tự bị biến đổi.
  // Ta dựng chuỗi từ event.code (phím vật lý) nên không phụ thuộc bộ gõ.
  function scanChar(e){
    const c=e.code;
    let m=/^Key([A-Z])$/.exec(c); if(m) return e.shiftKey?m[1]:m[1].toLowerCase();
    m=/^Digit([0-9])$/.exec(c); if(m) return e.shiftKey?')!@#$%^&*('[+m[1]]:m[1];
    m=/^Numpad([0-9])$/.exec(c); if(m) return m[1];
    const map={Minus:['-','_'],Equal:['=','+'],Period:['.','>'],Comma:[',','<'],Slash:['/','?'],
      Backslash:['\\','|'],Semicolon:[';',':'],Quote:["'",'"'],BracketLeft:['[','{'],BracketRight:[']','}'],
      NumpadDecimal:['.','.'],NumpadSubtract:['-','-'],NumpadAdd:['+','+'],NumpadDivide:['/','/'],NumpadMultiply:['*','*'],Space:[' ',' ']};
    if(map[c]) return e.shiftKey?map[c][1]:map[c][0];
    return null;
  }
  // Chống bộ gõ tiếng Việt cho ô quét mã: dùng CHUNG /js/scan-input.js (OMSScan).
  // Trước đây file này giữ một bản giải-Telex riêng, nhưng cách đó đảo sai thứ tự phím dấu
  // (quét "WMSC" -> "WSMC"). OMSScan theo dõi từng thay đổi nên giữ đúng thứ tự đã gõ.
  // Ô nào cần IN HOA thì tự đặt data-scan-upper trong HTML. KHÔNG ép IN HOA ở đây:
  // SKU và serial có hoa-thường lẫn lộn HỢP LỆ (vd AULAF108Pro, W3Hi75YH..., WKS75ProTA...).
  function attachScan(el, onEnter){
    if(!el) return;
    if(window.OMSScan){ window.OMSScan.harden(el, onEnter); return; }
    // Dự phòng nếu scan-input.js chưa nạp được: vẫn chạy được, chỉ không chống bộ gõ.
    el.setAttribute('autocomplete','off'); el.setAttribute('spellcheck','false');
    el.addEventListener('keydown', e=>{
      if(e.key==='Enter'){ e.preventDefault(); onEnter(el.value.trim()); }
    });
  }

  /* ---------- Sự kiện ---------- */
  function bind(){
    $('startBtn').onclick=startSystem;
    $('stopSysBtn').onclick=stopSystem;
    $('finishBtn').onclick=()=>finishOrder();
    $('grantBtn').onclick=listDevices;
    $('pickFolderBtn').onclick=pickFolder;
    $('saveRecipientBtn').onclick=saveRecipient;
    attachScan($('trackingInput'), v=>{ const c=(v||'').trim(); if(c) startTrackingFlow(c,false); });
    attachScan($('skuInput'), v=>onSkuEnter(v));
    // Gõ tay >=2 ký tự -> gợi ý sản phẩm (debounce 350ms: máy quét gõ xong + Enter trước khi gợi ý kịp hiện)
    const skuEl=$('skuInput');
    skuEl.addEventListener('input', ()=>{ clearTimeout(state.searchTimer);
      const q=skuEl.value; if(q.trim().length<2){ hideDropdown(); return; }
      state.searchTimer=setTimeout(()=>searchProducts(q), 350); });
    skuEl.addEventListener('keydown', e=>{
      const open=$('skuDropdown').style.display==='block' && state.ddItems.length;
      if(e.key==='ArrowDown' && open){ e.preventDefault(); highlightDd((state.ddIndex+1)%state.ddItems.length); }
      else if(e.key==='ArrowUp' && open){ e.preventDefault(); highlightDd((state.ddIndex-1+state.ddItems.length)%state.ddItems.length); }
      else if(e.key==='Escape'){ hideDropdown(); }
    });
    $('skuDropdown').addEventListener('mousedown', e=>{ const it=e.target.closest('.pk-dd-item'); if(it){ e.preventDefault(); pickDropdown(Number(it.dataset.i)); } });
    document.addEventListener('click', e=>{ if(!e.target.closest('#skuDropdown') && e.target!==skuEl) hideDropdown(); });
    $('requireSerial').addEventListener('change', ()=>{ renderItems({items:state.items, totalAmount:$('totalBox').textContent.replace(/[^\d]/g,'')}); });
    attachScan($('serialInput'), v=>onSerialScanned(v));
    $('itemsBody').addEventListener('change', e=>{ if(e.target.classList && e.target.classList.contains('pk-price-in')) updateItemPrice(e.target.dataset.id, e.target.value); });
    $('itemsBody').addEventListener('keydown', e=>{ if(e.key==='Enter' && e.target.classList && e.target.classList.contains('pk-price-in')){ e.preventDefault(); e.target.blur(); } });
    $('itemsBody').addEventListener('click', e=>{ const b=e.target.closest && e.target.closest('.pk-del'); if(b) removeItemLine(b.dataset.id); });
    if($('webList')) $('webList').addEventListener('click', e=>{ const b=e.target.closest && e.target.closest('.pk-web-item'); if(b) openWebOrder(b.dataset.code); });
    bindSettingsPersist();
    bindLeaveGuard();
    window.addEventListener('focus', refreshReadOnlyItems);   // sửa đơn ở tab khác xong quay lại trạm
  }

  document.addEventListener('DOMContentLoaded', ()=>{
    if(!$('startBtn')) return;
    initScanner(); bind(); restoreFolder();
    // Mở từ trang chi tiết đơn: /ui/packing?order=DH... -> mở đơn ngay khi bật camera
    const qOrder=new URLSearchParams(location.search).get('order');
    if(qOrder){ state.queuedOrder=qOrder.trim(); toast('Bấm "Bắt đầu hệ thống" để bật camera và mở đơn '+state.queuedOrder+'.','ok'); }
    loadAwaiting(); setInterval(()=>{ if(!state.order) loadAwaiting(); }, 60000);
    const pm=pickMime(); $('codecName').textContent=pm.mime?pm.mime.split(';')[0].replace('video/',''):'—';
    // thử liệt kê camera sẵn (tên sẽ ẩn cho tới khi cấp quyền)
    if(navigator.mediaDevices && navigator.mediaDevices.enumerateDevices){ listDevices().catch(()=>{}); }
  });
})();
