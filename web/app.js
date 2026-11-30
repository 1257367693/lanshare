'use strict';

/* ============================================================
   局域网互传 · 前端传输引擎
   - 上传：文件切片 + 多分片并行 + 失败重试 + 实时进度/速度
   - 下载：单流实时进度；中等文件走多连接 Range 并行
   ============================================================ */

const $ = (sel, root = document) => root.querySelector(sel);

const LS_DEVICE = 'lanshare.device';
const MAX_PARALLEL_FILES = 3;   // 同时上传的文件数
const DL_PARALLEL_MAX = 256 * 1024 * 1024;
const DL_NATIVE_MIN = 1024 * 1024 * 1024;
const IS_MOBILE = /Android|iPhone|iPad|iPod|Mobile/i.test(navigator.userAgent);
const IS_NATIVE_APP = !!(window.LanShareAndroid || window.__LANSHARE_APP__);   // 安卓 WebView 壳
const UPLOAD_CONCURRENCY = IS_MOBILE ? 3 : 6;   // 单文件并行分片数

const state = {
  device: '',
  files: [],
  filter: '',
  transfers: new Map(),
  seq: 0,
  ownUploads: new Set(),
};

/* ---------------- 基础工具 ---------------- */

const UNITS = ['B', 'KB', 'MB', 'GB', 'TB'];

function fmtSize(n, digits = 1) {
  n = Number(n) || 0;
  if (n < 1024) return n + ' B';
  let i = 0, v = n;
  while (v >= 1024 && i < UNITS.length - 1) { v /= 1024; i++; }
  return (v >= 100 ? Math.round(v) : v.toFixed(digits)) + ' ' + UNITS[i];
}

function fmtSpeed(n) { return fmtSize(n, 1) + '/s'; }

function fmtDur(sec) {
  sec = Math.max(0, Math.round(sec));
  if (sec < 60) return sec + ' 秒';
  if (sec < 3600) return Math.floor(sec / 60) + ' 分 ' + (sec % 60) + ' 秒';
  return Math.floor(sec / 3600) + ' 小时 ' + Math.floor((sec % 3600) / 60) + ' 分';
}

function fmtAgo(ts) {
  const d = Date.now() / 1000 - (Number(ts) || 0);
  if (d < 60) return '刚刚';
  if (d < 3600) return Math.floor(d / 60) + ' 分钟前';
  if (d < 86400) return Math.floor(d / 3600) + ' 小时前';
  if (d < 86400 * 7) return Math.floor(d / 86400) + ' 天前';
  const dt = new Date(ts * 1000);
  return `${dt.getMonth() + 1}月${dt.getDate()}日`;
}

function esc(s) {
  return String(s).replace(/[&<>"']/g, (c) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]
  ));
}

let toastTimer = 0;
function toast(msg) {
  const el = $('#toast');
  el.textContent = msg;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 2600);
}

async function api(method, url, body) {
  const opt = { method, cache: 'no-store' };
  if (body !== undefined) {
    opt.headers = { 'Content-Type': 'application/json' };
    opt.body = JSON.stringify(body);
  }
  const res = await fetch(url, opt);
  const text = await res.text();
  let data = null;
  try { data = text ? JSON.parse(text) : null; } catch (e) { data = { error: text }; }
  if (!res.ok) throw new Error((data && data.error) || ('HTTP ' + res.status));
  return data;
}

function sumMap(m) {
  let s = 0;
  for (const v of m.values()) s += v;
  return s;
}

/* ---------------- 设备标识 ---------------- */

function guessDevice() {
  const ua = navigator.userAgent;
  const base = /Android/i.test(ua) ? '安卓手机'
    : /iPhone/i.test(ua) ? 'iPhone'
      : /iPad/i.test(ua) ? 'iPad'
        : /Windows/i.test(ua) ? 'Windows 电脑'
          : /Macintosh/i.test(ua) ? 'Mac 电脑'
            : /Linux/i.test(ua) ? 'Linux 设备' : '浏览器设备';
  return base;
}

function initDevice() {
  let name = '';
  try { name = localStorage.getItem(LS_DEVICE) || ''; } catch (e) { /* 隐私模式 */ }
  if (!name) {
    name = guessDevice();
    try { localStorage.setItem(LS_DEVICE, name); } catch (e) { /* ignore */ }
  }
  state.device = name;
  $('#deviceName').textContent = name;
}

/* ---------------- 传输任务 ---------------- */

function addTransfer(kind, name, size) {
  const t = {
    key: 't' + (++state.seq),
    kind, name, size: Number(size) || 0,
    loaded: 0, done: 0,
    inFlight: new Map(),
    xhrs: new Set(),
    samples: [],
    speed: 0,
    speedAt: 0,
    status: 'active',          // active | paused | done | error | cancel
    msg: '',
    started: performance.now(),
    finished: 0,
    id: '',
    waiters: [],               // 暂停时挂起的分片 worker，恢复时统一唤醒
    ctrl: null,                // 下载用的 AbortController
    pausedAt: 0,
  };
  state.transfers.set(t.key, t);
  return t;
}

const tNodes = new Map();

const ICON_X =
  '<svg viewBox="0 0 24 24" width="11" height="11" fill="none" stroke="currentColor" stroke-width="2.6" ' +
  'stroke-linecap="round"><path d="M6 6l12 12M18 6L6 18"/></svg>';

function syncTransfers() {
  const ul = $('#tList');
  const panel = $('#transferPanel');
  if (!state.transfers.size) {
    panel.classList.add('hidden');
    ul.innerHTML = '';
    tNodes.clear();
    return;
  }
  panel.classList.remove('hidden');

  let active = 0, paused = 0;
  for (const [key, t] of state.transfers) {
    let n = tNodes.get(key);
    if (!n) {
      const li = document.createElement('li');
      li.className = 'trow';
      li.dataset.key = key;
      li.innerHTML =
        '<div class="trow-top">' +
        `<span class="tkind">${t.kind === 'upload' ? '上传' : '下载'}</span>` +
        '<span class="tname"></span><span class="tstat"></span>' +
        '<span class="tacts">' +
        '<button class="tbtn" type="button" data-act="pause"></button>' +
        `<button class="tbtn x" type="button" data-act="cancel" title="取消" aria-label="取消">${ICON_X}</button>` +
        '</span>' +
        '</div><div class="bar"><i></i></div>' +
        '<div class="trow-meta"><span class="l"></span><span class="r"></span></div>';
      li.querySelector('.tname').textContent = t.name;
      li.querySelector('.tname').title = t.name;
      ul.appendChild(li);
      n = {
        row: li,
        bar: li.querySelector('.bar > i'),
        stat: li.querySelector('.tstat'),
        left: li.querySelector('.l'),
        right: li.querySelector('.r'),
        acts: li.querySelector('.tacts'),
        pauseBtn: li.querySelector('button[data-act="pause"]'),
      };
      tNodes.set(key, n);
    }

    const pct = t.size > 0 ? Math.min(100, (t.loaded / t.size) * 100) : (t.status === 'done' ? 100 : 0);
    n.bar.style.width = pct.toFixed(1) + '%';

    // 只在真正结束时收起按钮；暂停要留着「继续」
    const over = t.status === 'done' || t.status === 'error' || t.status === 'cancel';
    n.acts.style.display = over ? 'none' : '';
    if (!over) {
      n.pauseBtn.style.display = t.kind === 'upload' ? '' : 'none';
      n.pauseBtn.textContent = t.status === 'paused' ? '继续' : '暂停';
      n.pauseBtn.title = t.status === 'paused' ? '继续上传' : '暂停上传';
    }

    if (t.status === 'done') {
      n.row.className = 'trow done';
      n.stat.textContent = '完成';
      n.left.textContent = fmtSize(t.size);
      const secs = ((t.finished || performance.now()) - t.started) / 1000;
      n.right.textContent = `用时 ${fmtDur(secs)} · 平均 ${fmtSpeed(t.size / Math.max(secs, 0.15))}`;
    } else if (t.status === 'error') {
      n.row.className = 'trow error';
      n.stat.textContent = '失败';
      n.left.textContent = `${fmtSize(t.loaded)} / ${fmtSize(t.size)}`;
      n.right.textContent = t.msg || '传输失败';
    } else if (t.status === 'cancel') {
      n.row.className = 'trow error';
      n.stat.textContent = '已取消';
      n.left.textContent = `${fmtSize(t.loaded)} / ${fmtSize(t.size)}`;
      n.right.textContent = '';
    } else if (t.status === 'paused') {
      n.row.className = 'trow paused';
      paused++;
      n.stat.textContent = '已暂停';
      n.left.textContent = `${fmtSize(t.loaded)} / ${fmtSize(t.size)}`;
      const ptxt = pct >= 99.95 ? '100%' : (pct < 10 ? pct.toFixed(1) : pct.toFixed(0)) + '%';
      n.right.textContent = `${ptxt} · 待继续`;
    } else {
      n.row.className = 'trow';
      active++;
      // 大文件时 24 MB 分片只占 0.3%，整数百分比会长时间停在 0，这里保留一位小数
      const txt = pct >= 99.95 ? '99%' : (pct < 10 ? pct.toFixed(1) : pct.toFixed(0)) + '%';
      n.stat.textContent = txt;
      n.left.textContent = `${fmtSize(t.loaded)} / ${fmtSize(t.size)}`;
      const eta = t.speed > 1024 ? (t.size - t.loaded) / t.speed : 0;
      if (!t.loaded) {
        n.right.textContent = '正在连接…';
      } else {
        n.right.textContent = fmtSpeed(t.speed) + (eta > 0 && eta < 3599 ? ' · 剩余 ' + fmtDur(eta) : '');
      }
    }
  }

  $('#tCount').textContent = active ? `${active} 项` : (paused ? `${paused} 项已暂停` : '');
}

/* ---------------- 暂停 / 继续 / 取消 ---------------- */

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

function waitResume(t) {
  if (t.status !== 'paused') return Promise.resolve();
  return new Promise((res) => t.waiters.push(res));
}

function wakeWaiters(t) {
  for (const fn of t.waiters.splice(0)) fn();
}

/** 暂停：中断在途分片请求，worker 停在恢复闸门处，不再发新请求 */
function pauseTransfer(t) {
  if (t.status !== 'active') return;
  t.status = 'paused';
  t.pausedAt = performance.now();
  t.speed = 0;
  t.samples.length = 0;
  for (const xhr of Array.from(t.xhrs)) {
    try { xhr.abort(); } catch (e) { /* ignore */ }
  }
  syncTransfers();
}

function resumeTransfer(t) {
  if (t.status !== 'paused') return;
  t.status = 'active';
  t.pausedAt = 0;
  t.samples.length = 0;
  t.speedAt = performance.now();
  wakeWaiters(t);
  syncTransfers();
}

function cancelTransfer(t) {
  if (t.status !== 'active' && t.status !== 'paused') return;
  t.status = 'cancel';
  for (const xhr of Array.from(t.xhrs)) {
    try { xhr.abort(); } catch (e) { /* ignore */ }
  }
  if (t.ctrl) {
    try { t.ctrl.abort(); } catch (e) { /* ignore */ }
  }
  wakeWaiters(t);
  if (t.kind === 'upload' && t.id) {
    fetch(`/api/upload/${t.id}/abort`, { method: 'POST' }).catch(() => {});
  }
  syncTransfers();
}

function tick() {
  const now = performance.now();
  let agg = 0;
  for (const t of state.transfers.values()) {
    if (t.status !== 'active') continue;
    // 滑动窗口测速：浏览器上报进度是批量到达的，窗口太短会把速度算成 0，
    // 这里放大到 3 秒，并在没有新样本的间隙保留上一次非零速度。
    t.samples.push({ t: now, b: t.loaded });
    while (t.samples.length > 2 && now - t.samples[0].t > 3000) t.samples.shift();
    const first = t.samples[0];
    const dt = (now - first.t) / 1000;
    if (dt > 0.3) {
      const inst = Math.max(0, (t.loaded - first.b) / dt);
      if (inst > 0) {
        t.speed = inst;
        t.speedAt = now;
      } else if (now - (t.speedAt || 0) > 2500) {
        t.speed = 0;
      }
    }
    agg += t.speed;
  }
  $('#aggSpeed').textContent = fmtSpeed(agg);
  syncTransfers();
}

setInterval(tick, 400);

/* ---------------- 上传 ---------------- */

function putChunk(url, blob, t, onProgress) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    t.xhrs.add(xhr);
    xhr.open('PUT', url, true);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.timeout = 180000;

    // 停滞看门狗：分片长时间没有任何字节推进就主动断开重试。
    // 此前只靠 3 分钟超时 ×3 次重试，手机侧一旦卡住，页面会长时间停在 0%。
    let sawProgress = false;
    let beat = performance.now();
    const watchdog = setInterval(() => {
      const now = performance.now();
      const limit = sawProgress ? 20000 : 90000;
      if (now - beat > limit) {
        clearInterval(watchdog);
        try { xhr.abort(); } catch (e) { /* ignore */ }
      }
    }, 1000);

    xhr.upload.onprogress = (e) => {
      sawProgress = true;
      beat = performance.now();
      onProgress(e.loaded);
    };
    const done = () => { clearInterval(watchdog); t.xhrs.delete(xhr); };
    xhr.onload = () => {
      done();
      if (xhr.status >= 200 && xhr.status < 300) return resolve();
      let msg = 'HTTP ' + xhr.status;
      try { const j = JSON.parse(xhr.responseText); if (j && j.error) msg = j.error; } catch (e) { /* ignore */ }
      reject(new Error(msg));
    };
    xhr.onerror = () => { done(); reject(new Error('网络中断')); };
    xhr.onabort = () => { done(); reject(new Error(sawProgress ? '传输停滞已断开重试' : '分片无法开始传输')); };
    xhr.ontimeout = () => { done(); reject(new Error('请求超时')); };
    xhr.send(blob);
  });
}

async function uploadFile(file) {
  const t = addTransfer('upload', file.name, file.size);
  try {
    const init = await api('POST', '/api/upload/init', {
      name: file.name,
      size: file.size,
      uploader: state.device,
    });
    const { id, chunkSize, total } = init;
    t.id = id;
    state.ownUploads.add(id);

    if (!file.size) {
      await api('POST', `/api/upload/${id}/complete`, {});
      t.status = 'done';
      t.finished = performance.now();
      return;
    }

    let cursor = 0;
    const workers = Math.min(UPLOAD_CONCURRENCY, total);
    const worker = async () => {
      for (;;) {
        if (t.status === 'cancel' || t.status === 'error') return;
        await waitResume(t);                       // 暂停期间停在这里，不发新分片
        if (t.status !== 'active') return;

        const i = cursor++;
        if (i >= total) return;
        const start = i * chunkSize;
        const end = Math.min(start + chunkSize, file.size);
        const blob = file.slice(start, end);

        let tries = 0;
        for (;;) {
          try {
            await putChunk(`/api/upload/${id}/${i}`, blob, t, (loaded) => {
              // 取最大值：分片被暂停/重试打断后重发，进度不会往回跳
              t.inFlight.set(i, Math.max(t.inFlight.get(i) || 0, loaded));
              t.loaded = t.done + sumMap(t.inFlight);
            });
            break;
          } catch (e) {
            if (t.status === 'paused') {
              await waitResume(t);
              if (t.status !== 'active') return;
              continue;                            // 恢复后重发这个分片（服务端按偏移覆盖）
            }
            if (t.status !== 'active') return;      // 已取消或已失败，别空转重试
            tries++;
            if (tries >= 3) throw e;
            await sleep(400 * tries);
          }
        }

        t.inFlight.delete(i);
        t.done += blob.size;
        t.loaded = t.done + sumMap(t.inFlight);
      }
    };

    await Promise.all(Array.from({ length: workers }, worker));
    if (t.status === 'cancel') return;
    await waitResume(t);                           // 最后一刻被暂停也要停住
    if (t.status !== 'active') return;

    await api('POST', `/api/upload/${id}/complete`, {});
    t.loaded = t.size;
    t.status = 'done';
    t.finished = performance.now();
  } catch (e) {
    if (t.status === 'cancel') return;
    t.status = 'error';
    t.msg = e.message || '上传失败';
    if (/会话/.test(t.msg)) {
      t.msg = '上传会话已失效，请重新上传';
    } else if (t.size >= 1024 * 1024 * 1024) {
      t.msg += '；超大文件建议改用电脑端上传，浏览器读取 GB 级文件可能被系统限制';
    }
    // 断开其余在途分片，再去删服务端的残片
    for (const xhr of Array.from(t.xhrs)) {
      try { xhr.abort(); } catch (err) { /* ignore */ }
    }
    if (t.id) fetch(`/api/upload/${t.id}/abort`, { method: 'POST' }).catch(() => {});
    toast(`上传失败：${t.name}（${t.msg}）`);
  }
}

const queue = [];
let activeFiles = 0;

function enqueueFiles(list) {
  for (const f of list) queue.push(f);
  pump();
}

function pump() {
  while (activeFiles < MAX_PARALLEL_FILES && queue.length) {
    const f = queue.shift();
    activeFiles++;
    uploadFile(f).finally(() => { activeFiles--; pump(); });
  }
}

/* ---------------- 下载 ---------------- */

function dlUrl(id, extra) {
  return '/dl/' + encodeURIComponent(id) + (extra || '');
}

function saveBlob(blob, name) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  a.rel = 'noopener';
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 120000);
}

function nativeDownload(file) {
  const a = document.createElement('a');
  // n= 参数供安卓壳读取，作为系统下载器的文件名
  a.href = dlUrl(file.id, '?dl=1&n=' + encodeURIComponent(file.name));
  a.download = file.name;
  a.rel = 'noopener';
  document.body.appendChild(a);
  a.click();
  a.remove();
}

async function downloadStreaming(file, t) {
  const res = await fetch(dlUrl(file.id), { cache: 'no-store', signal: t.ctrl.signal });
  if (!res.ok) throw new Error('HTTP ' + res.status);
  if (!res.body || !res.body.getReader) {
    const blob = await res.blob();
    if (t.status === 'cancel') return;
    saveBlob(blob, file.name);
    return;
  }
  const reader = res.body.getReader();
  const parts = [];
  for (;;) {
    if (t.status === 'cancel') {
      try { await reader.cancel(); } catch (e) { /* ignore */ }
      return;
    }
    const { done, value } = await reader.read();
    if (done) break;
    parts.push(value);
    t.loaded += value.length;
  }
  const blob = new Blob(parts, { type: file.mime || 'application/octet-stream' });
  parts.length = 0;
  if (t.status === 'cancel') return;
  saveBlob(blob, file.name);
}

async function downloadParallel(file, t) {
  const RANGE = 4 * 1024 * 1024;
  const CONC = IS_MOBILE ? 3 : 4;
  const n = Math.ceil(file.size / RANGE);
  const parts = new Array(n);
  let cursor = 0;

  const worker = async () => {
    for (;;) {
      if (t.status === 'cancel') return;
      const i = cursor++;
      if (i >= n) return;
      const s = i * RANGE;
      const e = Math.min(s + RANGE, file.size) - 1;
      const res = await fetch(dlUrl(file.id), {
        headers: { Range: `bytes=${s}-${e}` },
        cache: 'no-store',
        signal: t.ctrl.signal,
      });
      if (res.status !== 206 && res.status !== 200) throw new Error('HTTP ' + res.status);
      parts[i] = new Uint8Array(await res.arrayBuffer());
      t.loaded = parts.reduce((acc, p) => acc + (p ? p.length : 0), 0);
    }
  };

  await Promise.all(Array.from({ length: Math.min(CONC, n) }, worker));
  if (t.status === 'cancel') return;
  const blob = new Blob(parts, { type: file.mime || 'application/octet-stream' });
  parts.length = 0;
  saveBlob(blob, file.name);
}

async function downloadFile(file) {
  if (!file.size) {
    nativeDownload(file);
    toast('空文件已下载');
    return;
  }
  // WebView 壳 / 超大文件：交给下载器，避免内存峰值与 blob 兼容问题
  if (IS_NATIVE_APP || file.size > DL_NATIVE_MIN) {
    nativeDownload(file);
    toast(IS_NATIVE_APP
      ? '已加入系统下载：' + file.name
      : '大文件已交给浏览器下载，进度请查看浏览器的下载栏');
    return;
  }

  const t = addTransfer('download', file.name, file.size);
  t.ctrl = new AbortController();
  try {
    if (!IS_MOBILE && file.size > 8 * 1024 * 1024 && file.size <= DL_PARALLEL_MAX) {
      await downloadParallel(file, t);
    } else {
      await downloadStreaming(file, t);
    }
    if (t.status === 'cancel') return;
    t.loaded = t.size;
    t.status = 'done';
    t.finished = performance.now();
  } catch (e) {
    if (t.status === 'cancel') return;
    t.status = 'error';
    t.msg = e.message || '下载失败';
    toast('下载失败：' + t.msg);
  }
}

/* ---------------- 文件列表 ---------------- */

const EXT_KIND = {
  png: 'img', jpg: 'img', jpeg: 'img', gif: 'img', webp: 'img', bmp: 'img', svg: 'img', heic: 'img',
  mp4: 'vid', mkv: 'vid', mov: 'vid', avi: 'vid', webm: 'vid', flv: 'vid', m4v: 'vid', ts: 'vid',
  mp3: 'aud', wav: 'aud', flac: 'aud', aac: 'aud', m4a: 'aud', ogg: 'aud',
  pdf: 'doc', doc: 'doc', docx: 'doc', xls: 'doc', xlsx: 'doc', ppt: 'doc', pptx: 'doc',
  txt: 'doc', md: 'doc', csv: 'doc', json: 'doc',
  zip: 'zip', rar: 'zip', '7z': 'zip', tar: 'zip', gz: 'zip', iso: 'zip',
};

function extOf(name) {
  const i = name.lastIndexOf('.');
  if (i < 0 || i === name.length - 1) return 'FILE';
  const e = name.slice(i + 1);
  return e.length <= 4 ? e.toUpperCase() : e.slice(0, 4).toUpperCase();
}

function renderFiles() {
  const q = state.filter.trim().toLowerCase();
  const files = q ? state.files.filter((f) => f.name.toLowerCase().includes(q)) : state.files;
  const ul = $('#fList');

  $('#fCount').textContent = state.files.length
    ? (q ? `${files.length} / ${state.files.length} 个文件` : `${state.files.length} 个文件`)
    : '';
  $('#empty').style.display = state.files.length ? 'none' : 'block';

  if (!files.length) {
    ul.innerHTML = q
      ? '<li class="empty"><p>没有匹配的文件</p></li>'
      : '';
    return;
  }

  ul.innerHTML = files.map((f) => {
    const ext = extOf(f.name);
    const kind = EXT_KIND[ext.toLowerCase()] || '';
    const meta = [fmtSize(f.size), fmtAgo(f.time), f.uploader ? '来自 ' + f.uploader : '']
      .filter(Boolean).map(esc).join(' · ');
    return (
      `<li class="frow" data-id="${esc(f.id)}">` +
      `<div class="fico ${kind}">${esc(ext)}</div>` +
      '<div class="fmain">' +
      `<div class="fname" title="${esc(f.name)}">${esc(f.name)}</div>` +
      `<div class="fmeta" title="${meta}">${meta}</div>` +
      '</div>' +
      '<div class="factions">' +
      '<button class="btn primary" data-act="dl" type="button">下载</button>' +
      `<button class="btn ghost" data-act="del" type="button" title="删除" aria-label="删除">${ICON_TRASH}</button>` +
      '</div></li>'
    );
  }).join('');
}

const ICON_TRASH =
  '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" ' +
  'stroke-linecap="round" stroke-linejoin="round"><path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13"/></svg>';

async function loadFiles() {
  try {
    const data = await api('GET', '/api/files');
    state.files = data.files || [];
    renderFiles();
  } catch (e) {
    /* 网络抖动时静默，SSE 会触发下一次刷新 */
  }
}

async function removeFile(file) {
  if (!window.confirm(`确定从共享列表删除「${file.name}」？`)) return;
  try {
    await api('DELETE', '/api/files/' + encodeURIComponent(file.id));
    toast('已删除');
  } catch (e) {
    toast('删除失败：' + e.message);
  }
}

/* ---------------- 实时事件 ---------------- */

let es = null;

function connectEvents() {
  if (es) { es.close(); es = null; }
  es = new EventSource('/api/events?device=' + encodeURIComponent(state.device));

  es.onmessage = (e) => {
    let ev;
    try { ev = JSON.parse(e.data); } catch (err) { return; }
    if (ev.type === 'added') {
      if (!state.ownUploads.has(ev.file.id)) toast(`收到新文件：${ev.file.name}`);
      state.ownUploads.delete(ev.file.id);
      loadFiles();
    } else if (ev.type === 'deleted') {
      loadFiles();
    } else if (ev.type === 'presence') {
      updatePresence(ev.devices || []);
    } else if (ev.type === 'net') {
      applyNet(ev.urls || []);
    }
  };

  es.onopen = () => setOnline(true);
  es.onerror = () => setOnline(false);
}

function setOnline(ok) {
  const dot = $('.dot');
  if (dot) dot.classList.toggle('live', !!ok);
  if (!ok) $('#onlineHint').textContent = '连接已断开，正在重连…';
}

function updatePresence(devices) {
  const others = devices.filter((d) => d !== state.device);
  const n = devices.length;
  $('#onlineHint').textContent = n <= 1
    ? '等待其他设备接入 · 同一 Wi-Fi 即可'
    : `${n} 台设备在线${others.length ? ' · ' + others.slice(0, 2).join('、') + (others.length > 2 ? '…' : '') : ''}`;
  setOnline(true);
}

let lastPrimary = '';

/** 用服务端侦测到的地址列表刷新二维码与文案 */
function applyNet(urls) {
  const isLocal = /^(localhost|127\.|\[::1\])/.test(location.hostname);
  const primary = isLocal && urls.length ? urls[0] : location.origin;

  if (primary !== lastPrimary) {
    const changed = !!lastPrimary;
    lastPrimary = primary;
    $('#addrText').textContent = primary;
    $('#addrText').dataset.addr = primary;
    $('#qrImg').src = '/api/qr?u=' + encodeURIComponent(primary);
    if (changed) toast('网络变化，地址已更新：' + primary);
  }

  const alts = urls.filter((u) => u !== primary);
  $('#altAddrs').textContent = alts.length ? '其他网卡地址：' + alts.join('   ') : '';
}

async function loadInfo() {
  try {
    const info = await api('GET', '/api/info');
    applyNet(info.urls || []);
  } catch (e) {
    if (!lastPrimary) {
      $('#addrText').textContent = location.origin;
      $('#addrText').dataset.addr = location.origin;
    }
  }
}

/* ---------------- 事件绑定 ---------------- */

function bind() {
  const dz = $('#dropzone');
  const picker = $('#filePicker');
  const mediaPicker = $('#mediaPicker');

  // 由 <label for> 原生触发选择器：安卓上才能弹出完整的「文件 / 相册 / 相机」入口
  $('#dzLabel').addEventListener('keydown', (e) => {
    if (e.key === 'Enter' || e.key === ' ') {
      e.preventDefault();
      picker.click();
    }
  });

  const onPicked = (input) => () => {
    if (input.files && input.files.length) enqueueFiles(input.files);
    input.value = '';
  };
  picker.addEventListener('change', onPicked(picker));
  mediaPicker.addEventListener('change', onPicked(mediaPicker));

  dz.addEventListener('dragenter', (e) => { e.preventDefault(); dz.classList.add('drag'); });
  dz.addEventListener('dragover', (e) => { e.preventDefault(); dz.classList.add('drag'); });
  dz.addEventListener('dragleave', (e) => {
    if (!dz.contains(e.relatedTarget)) dz.classList.remove('drag');
  });
  dz.addEventListener('drop', (e) => {
    e.preventDefault();
    dz.classList.remove('drag');
    const files = e.dataTransfer && e.dataTransfer.files;
    if (files && files.length) enqueueFiles(files);
  });
  ['dragover', 'drop'].forEach((ev) =>
    window.addEventListener(ev, (e) => e.preventDefault()));

  $('#fList').addEventListener('click', (e) => {
    const btn = e.target.closest('button[data-act]');
    if (!btn) return;
    const row = btn.closest('.frow');
    if (!row) return;
    const file = state.files.find((f) => f.id === row.dataset.id);
    if (!file) return;
    if (btn.dataset.act === 'dl') downloadFile(file);
    else if (btn.dataset.act === 'del') removeFile(file);
  });

  let searchTimer = 0;
  $('#search').addEventListener('input', (e) => {
    const v = e.target.value;
    clearTimeout(searchTimer);
    searchTimer = setTimeout(() => { state.filter = v; renderFiles(); }, 120);
  });

  $('#refreshBtn').addEventListener('click', loadFiles);

  // 传输行上的「暂停 / 继续 / 取消」
  $('#tList').addEventListener('click', (e) => {
    const btn = e.target.closest('button[data-act]');
    if (!btn) return;
    const row = btn.closest('.trow');
    if (!row) return;
    const t = state.transfers.get(row.dataset.key);
    if (!t) return;
    if (btn.dataset.act === 'pause') {
      if (t.status === 'paused') resumeTransfer(t);
      else pauseTransfer(t);
    } else if (btn.dataset.act === 'cancel') {
      cancelTransfer(t);
    }
  });

  $('#clearDone').addEventListener('click', () => {
    for (const [k, t] of state.transfers) {
      // 暂停中的任务还活着，不能当「已完成」清掉
      if (t.status === 'done' || t.status === 'error' || t.status === 'cancel') {
        state.transfers.delete(k);
        tNodes.delete(k);
      }
    }
    $('#tList').innerHTML = '';
    tNodes.clear();
    syncTransfers();
  });

  $('#deviceBtn').addEventListener('click', () => {
    const name = window.prompt('本机显示名称（其他设备看到的名字）', state.device);
    if (!name) return;
    const clean = name.trim().slice(0, 24);
    if (!clean || clean === state.device) return;
    state.device = clean;
    try { localStorage.setItem(LS_DEVICE, clean); } catch (e) { /* ignore */ }
    $('#deviceName').textContent = clean;
    connectEvents();
    toast('名称已更新为 ' + clean);
  });

  $('#copyAddr').addEventListener('click', async () => {
    const addr = $('#addrText').dataset.addr || $('#addrText').textContent;
    try {
      await navigator.clipboard.writeText(addr);
      toast('地址已复制');
    } catch (e) {
      const ta = document.createElement('textarea');
      ta.value = addr;
      document.body.appendChild(ta);
      ta.select();
      try { document.execCommand('copy'); toast('地址已复制'); } catch (err) { toast(addr); }
      ta.remove();
    }
  });

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) loadFiles();
  });
}

/* ---------------- 启动 ---------------- */

(function boot() {
  initDevice();
  bind();
  loadInfo();
  loadFiles();
  connectEvents();
  syncTransfers();
  setInterval(loadInfo, 30000);
  // __SELFTEST_HOOK__ 已移除
  if (IS_MOBILE) {
    const card = $('.connect');
    if (card) card.classList.add('no-qr');
    $('#connTitle').textContent = '在电脑上打开这个地址';
    $('.conn-sub').textContent = '电脑与手机连同一个 Wi-Fi，浏览器输入下面的地址即可互传';
  }

  // APP 内额外提供原生直传：GB 级文件走 Java 侧读取，绕开 WebView 的 Blob 限制
  if (window.LanShareAndroid && window.LanShareAndroid.isApp && window.LanShareAndroid.isApp()) {
    const sub = $('.dz-sub');
    if (sub && !$('#bigBtn')) {
      const btn = document.createElement('button');
      btn.id = 'bigBtn';
      btn.type = 'button';
      btn.className = 'link';
      btn.textContent = '大文件直传';
      sub.appendChild(document.createElement('br'));
      sub.appendChild(btn);
      btn.addEventListener('click', (e) => {
        e.stopPropagation();
        window.LanShareAndroid.pickBigFile();
      });
    }
  }

  window.addEventListener('beforeunload', (e) => {
    for (const t of state.transfers.values()) {
      if ((t.status === 'active' || t.status === 'paused') && t.kind === 'upload') {
        e.preventDefault();
        e.returnValue = '';
        return '';
      }
    }
  });

  // 暂停中的上传定期给服务端续期：服务端 30 分钟无活动会回收会话与 .part，
  // 暂停久了再点继续就会 404。这里每分钟 touch 一次保住会话。
  setInterval(() => {
    for (const t of state.transfers.values()) {
      if (t.status === 'paused' && t.kind === 'upload' && t.id) {
        fetch(`/api/upload/${t.id}/touch`, { method: 'POST' }).catch(() => {});
      }
    }
  }, 60000);
})();
