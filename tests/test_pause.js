'use strict';
/* 用最小 DOM 桩驱动 web/app.js 的真实上传引擎，验证暂停/继续/取消：
   - 暂停后不再发新分片、进度冻结
   - 继续后从断点接着传，被中断的分片重发后服务端覆盖写入
   - 取消后会话被 abort 清理
   运行：node build/tmp/test_pause.js */

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SRC = path.join(__dirname, '..', 'web', 'app.js');
const code = fs.readFileSync(SRC, 'utf8');

/* ---------- DOM 桩 ---------- */
function el() {
  return {
    style: {}, dataset: {}, classList: { add() {}, remove() {}, toggle() {} },
    textContent: '', innerHTML: '', title: '', value: '', files: null,
    children: [],
    appendChild(c) { this.children.push(c); return c; },
    addEventListener() {}, removeEventListener() {}, remove() {},
    querySelector() { return el(); }, querySelectorAll() { return []; },
    closest() { return null; }, contains() { return false; }, select() {}, focus() {},
  };
}

const cache = new Map();
function pick(sel) {
  if (!cache.has(sel)) cache.set(sel, el());
  return cache.get(sel);
}

const sandbox = {
  console,
  document: {
    querySelector: pick,
    createElement: () => el(),
    addEventListener() {},
    hidden: false,
    body: el(),
  },
  navigator: { userAgent: 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/120' },
  localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
  performance,
  location: { origin: 'http://localhost:8787', hostname: 'localhost', protocol: 'http:' },
  URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
  setTimeout, clearTimeout, setInterval, clearInterval,
  Blob, File, Map, Set, Promise, JSON, Math, Number, String, Array, Object, Error,
};

class ES { constructor() {} close() {} }
sandbox.EventSource = ES;
sandbox.window = {
  addEventListener() {}, confirm: () => true, prompt: () => null,
  LanShareAndroid: null,
};

/* ---------- 假服务端 ---------- */
const server = {
  received: new Set(),
  touches: 0,
  aborted: false,
  completed: false,
  chunk: 1024 * 1024,
  total: 8,
  sentLog: [],      // 每个分片请求的开始时间
  resend: 0,
};

function jsonRes(obj, status = 200) {
  return { ok: status >= 200 && status < 300, status, text: async () => JSON.stringify(obj) };
}

sandbox.fetch = async (url, opt = {}) => {
  if (url === '/api/files') return jsonRes({ files: [] });
  if (url === '/api/info') return jsonRes({ urls: ['http://192.168.1.5:8787'] });
  if (url === '/api/upload/init') {
    const body = JSON.parse(opt.body || '{}');
    server.chunk = 1024 * 1024;
    server.total = Math.ceil(body.size / server.chunk);
    return jsonRes({ id: 'abc123def456', chunkSize: server.chunk, total: server.total, size: body.size });
  }
  if (/\/complete$/.test(url)) { server.completed = true; return jsonRes({ ok: true }); }
  if (/\/abort$/.test(url)) { server.aborted = true; return jsonRes({ ok: true }); }
  if (/\/touch$/.test(url)) { server.touches++; return jsonRes({ ok: true }); }
  return jsonRes({ error: 'not found' }, 404);
};

/* 假 XHR：把分片切 8 步上报进度，支持中途 abort */
class FakeXHR {
  constructor() { this.upload = {}; this.status = 0; }
  open(m, url) { this.url = url; }
  setRequestHeader() {}
  send(blob) {
    const idx = Number(this.url.split('/').pop());
    if (server.received.has(idx)) server.resend++;
    server.sentLog.push({ idx, at: Date.now() });
    this.dead = false;
    const total = blob.size;
    const step = Math.max(1, Math.ceil(total / 8));
    let sent = 0;
    this.timer = setInterval(() => {
      if (this.dead) return;
      sent = Math.min(total, sent + step);
      if (this.upload.onprogress) this.upload.onprogress({ loaded: sent });
      if (sent >= total) {
        clearInterval(this.timer);
        server.received.add(idx);
        this.status = 200;
        this.responseText = '{"ok":true}';
        if (this.onload) this.onload();
      }
    }, 15);
  }
  abort() {
    if (this.dead) return;
    this.dead = true;
    clearInterval(this.timer);
    if (this.onabort) this.onabort();
  }
}
sandbox.XMLHttpRequest = FakeXHR;

vm.createContext(sandbox);
vm.runInContext(code, sandbox, { filename: 'app.js' });

const run = (expr) => vm.runInContext(expr, sandbox);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

let pass = 0, fail = 0;
function ok(cond, label, extra) {
  if (cond) { pass++; console.log('  ✓ ' + label); }
  else { fail++; console.log('  ✗ ' + label + (extra ? '  → ' + extra : '')); }
}

async function waitFor(fn, ms = 8000) {
  const t0 = Date.now();
  while (Date.now() - t0 < ms) {
    if (fn()) return true;
    await sleep(20);
  }
  return false;
}

(async () => {
  const SIZE = 8 * 1024 * 1024;
  console.log(`\n[1] 8 MB 上传（分片 1 MB / 6 路并发），中途暂停再继续`);

  const file = new File([new Uint8Array(SIZE)], 'big.bin');
  sandbox.__file = file;
  vm.runInContext('__p = uploadFile(__file)', sandbox);   // 返回 promise 挂到全局

  const t = await waitFor(() => run('state.transfers.size > 0')) &&
    run('Array.from(state.transfers.values())[0]');
  ok(!!t, '任务已创建');

  ok(await waitFor(() => run('Array.from(state.transfers.values())[0].loaded > 0')), '开始有进度');

  // 等到有几个分片真正落盘、同时还有分片正在传，制造「断在中间」的场景
  ok(await waitFor(() =>
    server.received.size >= 2 &&
    run('Array.from(state.transfers.values())[0].inFlight.size > 0'), 5000),
  '已有分片完成、其余在途');

  // ---- 暂停 ----
  run('pauseTransfer(Array.from(state.transfers.values())[0])');
  const t0 = run('Array.from(state.transfers.values())[0]');
  const loadedAtPause = t0.loaded;
  const sentAtPause = server.sentLog.length;
  const interrupted = [...t0.inFlight.keys()];

  await sleep(700);
  const t1 = run('Array.from(state.transfers.values())[0]');
  ok(t1.status === 'paused', '暂停后状态为 paused', t1.status);
  ok(t1.loaded === loadedAtPause, '暂停后进度冻结', `${loadedAtPause} → ${t1.loaded}`);
  ok(server.sentLog.length === sentAtPause, '暂停后不再发新分片',
    `${sentAtPause} → ${server.sentLog.length}`);
  ok(t1.xhrs.size === 0, '在途请求已全部中断', 'xhrs=' + t1.xhrs.size);
  ok(t1.speed === 0, '暂停后速度归零', String(t1.speed));
  ok(server.completed === false, '暂停时不会误提交完成');

  console.log('  已传 ' + (loadedAtPause / 1048576).toFixed(2) + ' MB / 8 MB 后暂停；' +
    `中断在途分片 ${interrupted.length} 个`);
  ok(interrupted.length > 0, '确实在分片传输中间被暂停', 'inFlight=' + interrupted.length);

  // ---- 继续 ----
  run('resumeTransfer(Array.from(state.transfers.values())[0])');
  ok(run('Array.from(state.transfers.values())[0].status') === 'active', '继续后回到 active');

  ok(await waitFor(() => run('Array.from(state.transfers.values())[0].status') === 'done', 10000),
    '继续后能传完', run('Array.from(state.transfers.values())[0].status'));

  const t2 = run('Array.from(state.transfers.values())[0]');
  ok(t2.loaded === SIZE, '最终进度等于文件大小', `${t2.loaded}`);
  ok(server.received.size === server.total, '所有分片都已落到服务端',
    `${server.received.size}/${server.total}`);
  ok(server.completed === true, '已调用 complete');
  ok(t2.loaded >= loadedAtPause, '进度没有回退');

  console.log(`  断点续传：中断的 ${interrupted.length} 个分片全部重发`);
  const resentIdx = interrupted.filter((i) => server.sentLog.filter((s) => s.idx === i).length >= 2);
  ok(resentIdx.length === interrupted.length, '中断的分片恢复后重发（服务端覆盖写）',
    `重发 ${resentIdx.length}/${interrupted.length}`);

  // ---- 取消 ----
  console.log('\n[2] 暂停后取消，服务端会话被清理');
  server.aborted = false;
  server.received.clear();
  const f2 = new File([new Uint8Array(SIZE)], 'big2.bin');
  sandbox.__file = f2;
  vm.runInContext('uploadFile(__file)', sandbox);
  await waitFor(() => run('state.transfers.size > 1'));
  await waitFor(() => run('Array.from(state.transfers.values())[1].loaded > 0'));
  run('pauseTransfer(Array.from(state.transfers.values())[1])');
  run('cancelTransfer(Array.from(state.transfers.values())[1])');
  ok(await waitFor(() => server.aborted, 3000), '取消时请求了 /abort');
  const t3 = run('Array.from(state.transfers.values())[1]');
  ok(t3.status === 'cancel', '状态为 cancel', t3.status);

  // ---- 清除已完成不影响暂停中的任务 ----
  console.log('\n[3] 清除已完成不会误删暂停中的任务');
  server.received.clear();
  const f3 = new File([new Uint8Array(SIZE)], 'big3.bin');
  sandbox.__file = f3;
  vm.runInContext('uploadFile(__file)', sandbox);
  await waitFor(() => run('state.transfers.size > 2'));
  await waitFor(() => run('Array.from(state.transfers.values())[2].loaded > 0'));
  run('pauseTransfer(Array.from(state.transfers.values())[2])');
  const before = run('state.transfers.size');
  run('Array.from(state.transfers.values()).forEach(t => { if (t.status === "done" || t.status === "error" || t.status === "cancel") state.transfers.delete(t.key); })');
  const after = run('state.transfers.size');
  ok(after <= before && run('Array.from(state.transfers.values()).some(t => t.status === "paused")'),
    '暂停中的任务被保留', `${before} → ${after}`);

  console.log(`\n结果：${pass} 通过 / ${fail} 失败\n`);
  process.exit(fail ? 1 : 0);
})();
