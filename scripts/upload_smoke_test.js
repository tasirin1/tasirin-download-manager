// Smoke test alur upload halaman remote (tanpa dependensi, cukup Node builtin).
// Dipanggil dari scripts/prepare_remote.py --check (CI). Baca remote.src.html,
// jalankan skrip utama dengan stub DOM/XHR, lalu mulai upload lewat jalur nyata
// (startFsUpload). Guard ini ada karena pemanggilan uploadFiles() pernah
// tertukar urutan argumen (fsProgressList dikirim sebagai `done`, callback
// sebagai `listEl`) sehingga upload selalu gagal diam-diam dengan
// "listEl.appendChild is not a function".
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SRC = path.resolve(__dirname, '..', 'remote.src.html');
const html = fs.readFileSync(SRC, 'utf8');
// Perbaikan regex (issue #1738): tag penutup kini boleh membawa atribut/
// spasi (`<\/script[^>]*>`) dan pencocokan case-insensitive (`i`), jadi
// varian `</script foo="bar">`, `</script >`, `</SCRIPT>` ikut dikenali —
// persis bypass yang dikeluhkan CodeQL "Bad HTML filtering regexp".
// Supresi `// codeql[js/bad-tag-filter]` sudah dicoba di b189e6f1 dan TIDAK
// menutup alert sesudah 2 analisis CodeQL penuh di main — jangan tambah
// supresi lagi, perbaiki regex-nya langsung. Regex ini BUKAN sanitasi
// HTML: masukannya berkas lokal repo sendiri (remote.src.html), bukan
// input penyerang, dan skrip ini hanya tes Node di CI.
const blocks = [...html.matchAll(/<script([^>]*)>([\s\S]*?)<\/script[^>]*>/gi)];
// Blok utama dipilih dari ISINYA, bukan indeksnya (issue #612): pola
// di atas menangkap semua tag script termasuk yang beratribut dan
// eksternal, jadi satu <script src=...> sebelum blok utama akan
// menggeser indeks dan uji meledak dengan TypeError yang menunjuk
// fungsi hilang — bukan penyebab sebenarnya. Skrip eksternal
// berbadan kosong tak akan pernah memuat penanda ini.
// Jangkarnya DEFINISI di awal baris, bukan teks penanda di mana pun
// (issue #627): komentar/dokumentasi yang menyebut nama fungsinya di
// blok lebih awal dulu bisa membajak find() sehingga blok bootstrap
// yang tereksekusi dan uji meledak dengan TypeError menyesatkan
// yang sama seperti pra-#612. Di antara blok yang memuat definisi
// sungguhan, pilih yang terbesar (blok utama).
const defRe = /^\s*function startFsUpload\s*\(/m;
const mainBlock = blocks
  .filter((b) => defRe.test(b[2]))
  .sort((a, b) => b[2].length - a[2].length)[0];
if (!mainBlock) {
  console.error('FAIL: blok <script> utama (memuat startFsUpload) tidak ditemukan di remote.src.html');
  process.exit(1);
}
const main = mainBlock[2];
// Semua blok inline dieksekusi berurutan dokumen (issue #2404):
// dulu hanya blok terbesar ber-startFsUpload yang jalan, jadi
// galat sintaks/runtime blok lain — termasuk blok kecil
// sesudahnya yang di browser menimpa definisi — lolos smoke.
// Blok eksternal (src) dan module tak bisa dieksekusi harness
// ini: vonis FAIL bernama (fail-closed), bukan dilewati diam.
// Tipe non-JS (application/json dsb.) bukan kode, dilewati.
function scriptType(attrs) {
  const m = /\btype\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/i.exec(attrs || '');
  return m ? (m[1] || m[2] || m[3] || '').trim().toLowerCase() : '';
}
const executableBlocks = [];
for (let i = 0; i < blocks.length; i++) {
  const attrs = blocks[i][1];
  const body = blocks[i][2];
  if (/\bsrc\s*=/i.test(attrs)) {
    console.error('FAIL: blok <script src> eksternal ke-' + i +
      ' tak bisa dieksekusi smoke (remote wajib satu berkas)');
    process.exit(1);
  }
  const type = scriptType(attrs);
  if (type === 'module') {
    console.error('FAIL: blok <script type=module> ke-' + i +
      ' tak bisa dieksekusi smoke — perbarui harness');
    process.exit(1);
  }
  if (type && type !== 'text/javascript' && type !== 'application/javascript') continue;
  if (body.trim()) executableBlocks.push(body);
}

// Aseri cermin CSS<->JS gap baris galeri (issue #1425): konstanta
// GAL_ROW_GAP di skrip utama WAJIB sama dengan row-gap .gal-grid di
// CSS berkas yang sama. Pemadatan CSS f3119449 dulu mengubah CSS-nya
// saja (14 -> 10) dan konstanta JS tertinggal, sehingga kompensasi
// tinggi restore galeri kelebihan 4px per baris.
const gapConst = /const GAL_ROW_GAP = (\d+);/.exec(main);
const galRule = /\.gal-grid\s*\{([^}]*)\}/.exec(html);
const gapCss = galRule && /gap:\s*(\d+)px\s+\d+px/.exec(galRule[1]);
if (!gapConst || !gapCss) {
  console.error('FAIL: GAL_ROW_GAP / gap .gal-grid tidak ditemukan untuk asersi cermin');
  process.exit(1);
}
if (parseInt(gapConst[1], 10) !== parseInt(gapCss[1], 10)) {
  console.error('FAIL: GAL_ROW_GAP=' + gapConst[1] + ' != row-gap .gal-grid=' + gapCss[1]);
  process.exit(1);
}

function makeEl(id) {
  return {
    id: id || '',
    _handlers: {},
    _text: '',
    style: {},
    dataset: {},
    value: '',
    files: [],
    disabled: false,
    checked: false,
    classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
    children: [],
    set textContent(v) { this._text = String(v); },
    get textContent() { return this._text; },
    set innerHTML(v) { this._html = String(v); this.children = []; },
    get innerHTML() { return this._html; },
    appendChild(c) { this.children.push(c); return c; },
    remove() {},
    querySelector() { return makeEl(); },
    querySelectorAll() { return []; },
    addEventListener(type, fn) { (this._handlers[type] = this._handlers[type] || []).push(fn); },
    removeEventListener() {},
    setAttribute() {}, getAttribute() { return null; },
    closest() { return null; },
    focus() {}, click() {}, scrollIntoView() {},
    getBoundingClientRect() { return { top: 0, height: 0 }; },
  };
}

const elements = {};
const requests = [];

// Server palsu yang MENOLAK, bukan selalu sukses (issue #1712): dulu
// FakeXHR menjawab 200 + ok:true untuk apa pun — upload tanpa auth,
// chunk di luar rentang, id tak valid, dan token verify salah semuanya
// lolos, jadi regresi klien di jalur itu tak pernah tertangkap uji ini.
// Kini ia meniru gerbang server nyata (HttpControlServer):
//   - cookie sesi `dm_pin` wajib cocok (pinOk, :781-800) — tanpa itu 401;
//   - id wajib `^[A-Za-z0-9_-]{8,64}$` (ServerSecurity.isUploadIdAllowed);
//   - chunk wajib -1 (single-shot) atau dalam [0, chunks) — di luar itu
//     200 + ok:false 'Invalid chunk index', seperti server nyata;
//   - token verify wajib sama dengan yang diterbitkan chunk terakhir.
//   - Semantik chunk server (issue #1800): offset WAJIB ada; chunk 0
//     wajib offset 0; ikatan sesi chunk pertama (nama/path/jumlah
//     chunk, #1575) mengikat chunk susulan — belok nama ditolak
//     'Upload session mismatch'; offset tak boleh melampaui byte
//     yang sudah diterima untuk id itu (lubang sparse ditolak
//     server) dan di bawah total hanya boleh berupa pengulangan
//     persis chunk yang sama (retry respons hilang) — sisanya
//     ditolak 'invalid offset'. Dulu offset tak diperiksa sama
//     sekali, jadi regresi klien pengirim offset salah lolos hijau.
// Duplikat chunk SENGAJA tidak ditolak di sini — server nyata pun
// menulis ulang chunk yang sama di offset yang sama — vonis di bawah
// yang menangkapnya lewat label chunk + isi byte per chunk.
// Cookie dibaca dari `document.cookie` (di-seed harness di bawah):
// FakeXHR mensimulasikan browser yang melampirkan cookie sesi secara
// otomatis pada XHR same-origin — klien JS sendiri tak pernah
// menyentuh cookie itu, jadi tanpa simulasi ini auth tak teramati.
const SMOKE_COOKIE = 'dm_pin=smoke-test-secret';
function cookieValue(header, name) {
  // Parse per nama seperti ServerSecurity.sessionCookieValue — bukan
  // indexOf mentah, supaya `xdm_pin=` tak cocok sebagai `dm_pin`.
  if (!header) return null;
  const parts = String(header).split(';');
  for (const p of parts) {
    const eq = p.indexOf('=');
    if (eq < 0) continue;
    if (p.slice(0, eq).trim() === name) return p.slice(eq + 1).trim();
  }
  return null;
}
// Injeksi galat jalur upload (issue #2336): antrean mode gagal
// yang dikonsumsi POST upload non-probe berikutnya — onerror,
// ontimeout, onabort, 500, respons non-JSON, dan onprogress.
const faultQueue = [];
let progressFired = 0;
const issuedVerify = {}; // id -> token verify chunk terakhir yang sukses
const seenChunks = {}; // id -> { chunkIdx: true } (chunk sukses)
const uploadState = {}; // id -> { name, path, chunks, total, sizes, offsets } (issue #1800)

// Stub snapshot/SSE (issue #1406): jalur snapshot (pollSnapshot,
// refresh, SSE) dulu tak teruji sama sekali — fetch menggantung dan
// EventSource bisu, jadi skrip yang rusak di jalur itu tetap hijau.
// fetch kini menyelesaikan JSON kalengan untuk /api/snapshot dan
// /api/downloads (URL lain tetap menggantung seperti sebelumnya);
// resolver /api/downloads ditahan agar tes bisa menyelesaikan
// snapshot yang basi SESUDAH SSE yang lebih baru diterapkan.
const eventSources = [];
let galleryRequests = 0;
let galleryResponse = { items: [], total: 1, hasMore: true };
const downloadsResolvers = [];
function snapItem(id, name) {
  return {
    id: id, fileName: name, url: 'https://example.com/' + name,
    addedAt: 1700000000000, state: 'COMPLETED', bytesDownloaded: 1000,
    totalBytes: 1000, progress: 100, speedBps: 0, etaSeconds: 0,
    speedLimitKbps: 0, finishedAt: 1700000001000, priority: 0,
    retryCount: 0, checksumVerified: false, progressPercentOverride: -1
  };
}
function jsonRes(obj) {
  return {
    ok: true, status: 200,
    json: () => Promise.resolve(obj),
    text: () => Promise.resolve(JSON.stringify(obj))
  };
}
function stubFetch(url) {
  const u = String(url);
  if (u.indexOf('/api/snapshot') >= 0) {
    return Promise.resolve(jsonRes({ items: [snapItem('snap1', 'snap.mp4')] }));
  }
  if (u.indexOf('/api/downloads') >= 0) {
    return new Promise((resolve) => { downloadsResolvers.push(resolve); });
  }
  // Listing FS + status PIN dijawab seperti server nyata agar
  // loadFs awal tak memicu fsMsg error (issue #2403).
  if (u.indexOf('/api/fs?') >= 0) {
    return Promise.resolve(jsonRes({ items: [], total: 0 }));
  }
  if (u.indexOf('/api/gallery') >= 0) {
    galleryRequests++;
    return Promise.resolve(jsonRes(galleryResponse));
  }
  if (u.indexOf('/api/pin_enabled') >= 0) {
    return Promise.resolve(jsonRes({ enabled: false }));
  }
  // URL tak dikenal: 404 JSON, bukan menggantung selamanya (#2336).
  return Promise.resolve({ ok: false, status: 404,
    json: () => Promise.resolve({ ok: false }),
    text: () => Promise.resolve('{"ok":false}') });
}

class FakeXHR {
  constructor() { this.upload = {}; this.headers = {}; this._probe = false; }
  open(m, u) { this.method = m; this.url = u; }
  setRequestHeader(name, value) { this.headers[name] = value; }
  send(body) {
    // Simulasi browser: cookie sesi dilampirkan otomatis pada XHR
    // same-origin — klien JS tak pernah menyetel header Cookie sendiri.
    if (typeof sandbox !== 'undefined' && sandbox.document && sandbox.document.cookie) {
      this.headers['Cookie'] = sandbox.document.cookie;
    }
    requests.push({
      method: this.method,
      url: this.url,
      bodySize: body && body.size ? body.size : 0,
      bodyData: body && typeof body.data === 'string' ? body.data : null,
      headers: this.headers,
      probe: !!this._probe
    });
    const u = new URL(this.url, 'http://x');
    if (!this._probe && this.method === 'POST' && faultQueue.length) {
      const mode = faultQueue.shift();
      requests[requests.length - 1].fault = mode;
      const selfF = this;
      if (mode === 'progress') {
        // Progres lalu lanjut normal di bawah.
        queueMicrotask(() => {
          if (selfF.upload && selfF.upload.onprogress) {
            progressFired++;
            selfF.upload.onprogress({ lengthComputable: true,
              loaded: Math.floor((body && body.size ? body.size : 0) / 2),
              total: body && body.size ? body.size : 0 });
          }
        });
      } else {
        queueMicrotask(() => {
          if (mode === 'error' && selfF.onerror) selfF.onerror();
          else if (mode === 'timeout' && selfF.ontimeout) selfF.ontimeout();
          else if (mode === 'abort' && selfF.onabort) selfF.onabort();
          else if (mode === '500') {
            selfF.status = 500;
            selfF.responseText = JSON.stringify({ ok: false, error: 'boom' });
            if (selfF.onload) selfF.onload();
          } else if (mode === 'nonjson') {
            selfF.status = 200;
            selfF.responseText = 'bukan json';
            if (selfF.onload) selfF.onload();
          }
        });
        return;
      }
    }
    const id = u.searchParams.get('id');
    const verify = u.searchParams.get('verify');
    const self = this;
    function respond(status, obj) {
      self.status = status;
      self.responseText = JSON.stringify(obj);
      queueMicrotask(() => self.onload && self.onload());
    }
    // Auth dulu, untuk SEMUA rute — seperti pinOk yang menggerbang
    // dispatch /api/* di server nyata. Tanpa cookie sesi yang cocok
    // jawabannya 401, bukan 200 + ok:true.
    if (cookieValue(this.headers['Cookie'], 'dm_pin') !== 'smoke-test-secret') {
      respond(401, { ok: false, error: 'unauthorized' });
      return;
    }
    // Rute persis (issue #2401): dulu semua GET diperlakukan
    // upload_verify dan semua POST upload, jadi klien yang
    // membelok ke /api/upload_evil tetap hijau. Server nyata
    // hanya mengenal dua rute ini untuk XHR upload.
    if (this.method === 'GET' && u.pathname !== '/api/upload_verify') {
      respond(404, { ok: false, error: 'not found' });
      return;
    }
    if (this.method !== 'GET' && !(this.method === 'POST' && u.pathname === '/api/upload')) {
      respond(404, { ok: false, error: 'not found' });
      return;
    }
    if (this.method === 'GET') {
      // upload_verify wajib membawa token yang diterbitkan chunk
      // terakhir id itu — token apa pun (atau tanpa token) ditolak.
      if (verify && issuedVerify[id] && verify === issuedVerify[id]) {
        respond(200, { ok: true, name: 'test.bin' });
      } else {
        respond(200, { ok: false });
      }
      return;
    }
    const chunk = parseInt(u.searchParams.get('chunk'), 10);
    const chunks = parseInt(u.searchParams.get('chunks'), 10);
    if (!id || !/^[A-Za-z0-9_-]{8,64}$/.test(id)) {
      respond(200, { ok: false, error: 'Invalid upload id' });
      return;
    }
    if (isNaN(chunks) || chunks < 1 || isNaN(chunk) || chunk < -1 || chunk >= chunks) {
      respond(200, { ok: false, error: 'Invalid chunk index' });
      return;
    }
    if (chunk >= 0) {
      // Semantik chunk server nyata (issue #1800) — lihat blok
      // komentar di atas class: offset wajib + ikatan sesi + offset
      // tak melampaui akumulasi byte id ini.
      const upName = u.searchParams.get('name');
      const upPath = u.searchParams.get('path');
      const offRaw = u.searchParams.get('offset');
      const off = offRaw === null ? NaN : parseInt(offRaw, 10);
      const clen = body && body.size ? body.size : 0;
      if (isNaN(off)) {
        respond(200, { ok: false, error: 'missing offset' });
        return;
      }
      if (chunk === 0 && off !== 0) {
        respond(200, { ok: false, error: 'invalid offset' });
        return;
      }
      let st = uploadState[id];
      if (st && (st.name !== upName || st.path !== upPath || st.chunks !== chunks)) {
        respond(200, { ok: false, error: 'Upload session mismatch' });
        return;
      }
      if (!st) {
        st = uploadState[id] = { name: upName, path: upPath, chunks: chunks, total: 0, sizes: {}, offsets: {} };
      }
      if (chunk === 0 && off === 0 && st.total > 0) {
        // Chunk 0 di atas tmp yang sudah ada = unggahan dimulai
        // ulang: server memotong tmp ke nol (#160) — total mulai lagi.
        st.total = 0; st.sizes = {}; st.offsets = {};
      }
      if (off > st.total) {
        respond(200, { ok: false, error: 'invalid offset' });
        return;
      }
      if (off < st.total && !(st.offsets[chunk] === off && st.sizes[chunk] === clen)) {
        respond(200, { ok: false, error: 'invalid offset' });
        return;
      }
      if (off === st.total) st.total += clen;
      st.sizes[chunk] = clen;
      st.offsets[chunk] = off;
    }
    if (chunk === -1) {
      // Single-shot (issue #2401): semantik server nyata —
      // body wajib non-kosong, respons ok+name TANPA pending/
      // token verify (tak ada finalisasi chunk). Dulu chunk -1
      // melewati semua cek dan tetap diterbitkan token verify.
      if (!body || !body.size) {
        respond(200, { ok: false, error: 'Invalid size' });
        return;
      }
      respond(200, { ok: true, name: 'test.bin' });
      return;
    }
    if (chunk >= 0) {
      (seenChunks[id] = seenChunks[id] || {})[chunk] = true;
    }
    const verifyToken = 'verify-' + id + '-' + chunk;
    if (chunk === chunks - 1) {
      issuedVerify[id] = verifyToken;
      respond(200, {
        ok: true, pending: true, name: 'test.bin', verify: verifyToken
      });
    } else {
      respond(200, { ok: true, name: 'test.bin', verify: verifyToken });
    }
  }
}

const sandbox = {
  console,
  document: {
    // Sesi login: di browser nyata cookie `dm_pin` dipasang server saat
    // login PIN lalu dilampirkan browser otomatis pada tiap XHR. Harness
    // me-seed jar-nya langsung — halaman sendiri tak pernah membaca
    // atau menulis document.cookie.
    cookie: SMOKE_COOKIE,
    getElementById(id) { return elements[id] || (elements[id] = makeEl(id)); },
    createElement() { return makeEl(); },
    querySelector() { return makeEl(); },
    querySelectorAll() { return []; },
    addEventListener() {}, removeEventListener() {},
    visibilityState: 'visible',
    title: '',
    documentElement: makeEl('documentElement'),
    body: makeEl('body'),
    head: makeEl('head'),
  },
  window: {
    _handlers: {},
    addEventListener(type, fn) { (this._handlers[type] = this._handlers[type] || []).push(fn); },
    removeEventListener() {},
    innerWidth: 800, innerHeight: 600,
    scrollY: 0,
    scrollTo() {},
    location: { search: '', pathname: '/', hash: '' },
  },
  location: { search: '', pathname: '/', hash: '', reload() {} },
  history: { replaceState() {}, pushState() {} },
  navigator: { userAgent: 'smoke-test', sendBeacon() {} },
  localStorage: { getItem() { return null; }, setItem() {}, removeItem() {} },
  sessionStorage: { getItem() { return null; }, setItem() {}, removeItem() {} },
  EventSource: Object.assign(function (url) {
    this.url = url;
    this.readyState = 1;
    this.onopen = null;
    this.onmessage = null;
    this.onerror = null;
    this.addEventListener = function () {};
    this.close = function () { this.readyState = 2; };
    eventSources.push(this);
  }, { CONNECTING: 0, OPEN: 1, CLOSED: 2 }),
  fetch: stubFetch,
  XMLHttpRequest: FakeXHR,
  FileReader: function () {},
  Image: function () { this.src = ''; },
  URLSearchParams,
  URL,
  Blob: function () {},
  File: function () {},
  setTimeout, clearTimeout, setInterval, clearInterval, queueMicrotask,
  requestAnimationFrame() {}, cancelAnimationFrame() {},
  alert() {}, confirm() { return true; },
};

try {
  executableBlocks.forEach(function (body, i) {
    if (i === 0) vm.runInNewContext(body, sandbox, { filename: 'remote-block-' + i + '.js' });
    else vm.runInContext(body, sandbox, { filename: 'remote-block-' + i + '.js' });
  });
} catch (e) {
  console.error('FAIL: skrip remote tidak bisa dimuat: ' + (e && e.message));
  process.exit(1);
}

// Spy fsMsg untuk mendeteksi pesan selesai (callback done startFsUpload).
const msgs = [];
sandbox.fsMsg = function (text, isErr) { msgs.push({ text: String(text), isErr: !!isErr }); };

// --- Tes navigasi & breadcrumb File Manager (guard regresi) ---
function fsExpect(cond, label) {
  if (!cond) {
    console.error('FAIL: ' + label);
    process.exit(1);
  }
}

const parts = sandbox.fsCrumbParts('f:/sdcard/Download/APK');
fsExpect(parts.length === 4, 'fsCrumbParts menghasilkan 4 bagian');
fsExpect(parts[0].path === '' && parts[parts.length - 1].label === 'APK', 'fsCrumbParts root + label terakhir');
fsExpect(parts[parts.length - 1].path === 'f:/sdcard/Download/APK', 'fsCrumbParts path terakhir benar');
const long = sandbox.collapseCrumbs(sandbox.fsCrumbParts('f:/a/b/c/d/e/f'));
fsExpect(long.length === 4 && long[1].dots === true, 'collapseCrumbs memendekkan breadcrumb panjang');

function fireWindow(type) {
  (sandbox.window._handlers[type] || []).forEach(function (h) {
    h({ preventDefault() {}, stopPropagation() {} });
  });
}
function fireEl(el, type) {
  (el._handlers[type] || []).forEach(function (h) {
    h({ preventDefault() {}, stopPropagation() {} });
  });
}

// Back-stack & popstate (Back Android/browser = naik folder)
vm.runInContext('fsPath = ""; fsBackStack.length = 0;', sandbox);
sandbox.location.hash = '#/files';
sandbox.fsNavigate('f:/sdcard');
sandbox.fsNavigate('f:/sdcard/Download');
fsExpect(vm.runInContext('fsBackStack.length', sandbox) === 2, 'back stack mencatat 2 folder');
fsExpect(vm.runInContext('fsPath', sandbox) === 'f:/sdcard/Download', 'fsPath mengikuti navigasi');
fireWindow('popstate');
fsExpect(vm.runInContext('fsPath', sandbox) === 'f:/sdcard', 'Back kembali ke folder sebelumnya');
fireWindow('popstate');
fsExpect(vm.runInContext('fsPath', sandbox) === '', 'Back kembali ke root storage');
fireWindow('popstate');
fsExpect(vm.runInContext('fsPath', sandbox) === '', 'Back di root tidak mengubah folder');

// Tombol Home (tombol Up dihapus atas keputusan owner — ikonnya
// tertukar dengan Upload File; naik folder lewat breadcrumb/back.
// Helper parentFsPath ikut dihapus pada issue #583: pemanggil
// terakhirnya adalah tombol Up itu, jadi tak ada pengguna nyata).
vm.runInContext('fsPath = "f:/sdcard/Download"; fsBackStack.length = 0;', sandbox);
fireEl(elements['fsHomeBtn'], 'click');
fsExpect(vm.runInContext('fsPath', sandbox) === '', 'tombol Home kembali ke root');

// Tombol Downloads di tab bar (guard regresi: tab Downloads sempat tanpa
// handler klik sehingga tidak bisa kembali dari File Manager/Galeri).
sandbox.location.hash = '#/files';
fireEl(elements['tabDownloads'], 'click');
fsExpect(sandbox.location.hash === '#/', 'tab Downloads kembali ke halaman download');

// Bilah status dihapus: applyServerStatus mempertahankan flag read-only
// dan banner pindah port tanpa elemen status-card.
vm.runInContext('serverReadOnly = false;', sandbox);
sandbox.applyServerStatus({ readOnly: true, appVersion: '1.0' });
fsExpect(vm.runInContext('serverReadOnly', sandbox) === true, 'applyServerStatus menetapkan serverReadOnly');
sandbox.location.port = '8082';
sandbox.applyServerStatus({ port: 8081, appVersion: '1.0' });
fsExpect(elements['connBannerText'].textContent.indexOf('Server moved to port 8081') >= 0,
  'applyServerStatus memunculkan banner pindah port');
// Port racunan userinfo tak boleh mengganti target reload (#2728).
sandbox.applyServerStatus({ port: '80@evil.example', appVersion: '1.0' });
fsExpect(vm.runInContext('connReloadTarget', sandbox).indexOf('evil.example') < 0,
  'applyServerStatus menolak port userinfo');
sandbox.applyServerStatus({ port: 99999, appVersion: '1.0' });
fsExpect(vm.runInContext('connReloadTarget', sandbox).indexOf('99999') < 0,
  'applyServerStatus menolak port di luar rentang');
delete sandbox.location.port;
vm.runInContext('serverReadOnly = false;', sandbox);

// Badge NEW untuk file yang baru di-upload
vm.runInContext('fsPath = "f:/sdcard"; fsNewBadges = {};', sandbox);
sandbox.fsMarkNew('f:/sdcard', 'video.mp4');
fsExpect(sandbox.fsIsNew('video.mp4') === true, 'badge NEW muncul untuk file baru');
fsExpect(sandbox.fsIsNew('lama.mp4') === false, 'badge NEW tidak muncul untuk file lain');


// --- Tes snapshot + SSE (issue #1406) ---
// Tiga asersi: (1) pollSnapshot menerapkan snapshot kalengan tanpa
// error, (2) pesan SSE diterapkan dan render-nya tidak melempar
// (sseFailCount tetap 0), (3) snapshot basi yang selesai belakangan
// (refresh yang fetch-nya ditahan) TIDAK menimpa state SSE yang lebih
// baru — penjaga snapSeq/snapApplied bekerja.
let snapshotDone = false;
async function runSnapshotTests() {
  sandbox.location.hash = '#/';
  await sandbox.pollSnapshot();
  let names = vm.runInContext('lastItems.map(function (i) { return i.fileName; }).join(",")', sandbox);
  fsExpect(names === 'snap.mp4', 'pollSnapshot menerapkan snapshot kalengan (dapat: ' + names + ')');

  const es = eventSources[eventSources.length - 1];
  fsExpect(!!es && typeof es.onmessage === 'function', 'EventSource bootstrap terhubung dan onmessage terpasang');
  es.onmessage({ data: JSON.stringify({ items: [snapItem('sse1', 'sse-new.mp4')] }) });
  fsExpect(vm.runInContext('sseFailCount', sandbox) === 0, 'render pesan SSE tidak melempar');
  names = vm.runInContext('lastItems.map(function (i) { return i.fileName; }).join(",")', sandbox);
  fsExpect(names === 'sse-new.mp4', 'pesan SSE menerapkan state terbaru (dapat: ' + names + ')');

  // refresh() dimulai (seq kecil), SSE kedua tiba lebih dulu
  // (snapApplied melompat), lalu fetch refresh dilepas dengan data
  // basi — hasilnya wajib dibuang.
  const pendingRefresh = sandbox.refresh().catch(function () {});
  await new Promise(function (r) { setTimeout(r, 20); });
  es.onmessage({ data: JSON.stringify({ items: [snapItem('sse2', 'sse-newer.mp4')] }) });
  const release = downloadsResolvers[downloadsResolvers.length - 1];
  if (release) release(jsonRes({ items: [snapItem('stale1', 'stale.mp4')] }));
  await pendingRefresh;
  await new Promise(function (r) { setTimeout(r, 20); });
  names = vm.runInContext('lastItems.map(function (i) { return i.fileName; }).join(",")', sandbox);
  fsExpect(names === 'sse-newer.mp4', 'snapshot basi tidak menimpa state SSE terbaru (dapat: ' + names + ')');
  // SSE onerror (issue #2336): tiga galat beruntun memunculkan
  // banner realtime; onopen mereset penghitung.
  fsExpect(typeof es.onerror === 'function', 'EventSource onerror terpasang');
  es.onerror(); es.onerror(); es.onerror();
  fsExpect(vm.runInContext('sseFailCount', sandbox) > 2,
    'SSE onerror menaikkan sseFailCount');
  fsExpect(elements['connBannerText'].textContent.indexOf('Realtime connection lost') >= 0,
    'SSE onerror memunculkan banner realtime');
  if (es.onopen) es.onopen();
  fsExpect(vm.runInContext('sseFailCount', sandbox) === 0,
    'SSE onopen mereset sseFailCount');
  // Galeri: halaman kosong ber-hasMore benar berhenti (issue
  // #2729), bukan berputar meminta halaman berikutnya.
  vm.runInContext(
    "galleryItems = [{ token: 'x', isVideo: false }];" +
    'galleryLoaded = 1; galleryPage = 1; galleryHasMore = true;',
    sandbox);
  await sandbox.loadGallery(false);
  await new Promise(function (r) { setTimeout(r, 20); });
  fsExpect(galleryRequests === 1
    && vm.runInContext('galleryHasMore', sandbox) === false,
    'halaman galeri kosong menghentikan hasMore (request: '
    + galleryRequests + ')');
  // Galeri: halaman duplikat ber-hasMore benar berhenti, bukan
  // berputar menambah duplikat tanpa batas (issue #2796).
  galleryResponse = {
    items: [{ token: 'x', isVideo: false }], total: 10,
    hasMore: true,
  };
  vm.runInContext(
    "galleryItems = [{ token: 'x', isVideo: false }];" +
    'galleryLoaded = 1; galleryPage = 1; galleryHasMore = true;' +
    'gallerySentinel = null;',
    sandbox);
  await sandbox.loadGallery(false);
  await new Promise(function (r) { setTimeout(r, 20); });
  fsExpect(galleryRequests === 2
    && vm.runInContext('galleryItems.length', sandbox) === 1
    && vm.runInContext('galleryHasMore', sandbox) === false,
    'halaman galeri duplikat menghentikan hasMore (request: '
    + galleryRequests + ')');
  // Sebagian duplikat + satu baru: item baru masuk, lalu halaman
  // duplikat berikutnya menghentikan rantai sentinel.
  galleryResponse = {
    items: [{ token: 'x', isVideo: false },
            { token: 'y', isVideo: false }],
    total: 10, hasMore: true,
  };
  vm.runInContext(
    "galleryItems = [{ token: 'x', isVideo: false }];" +
    'galleryLoaded = 2; galleryPage = 1; galleryHasMore = true;' +
    'gallerySentinel = null;',
    sandbox);
  await sandbox.loadGallery(false);
  await new Promise(function (r) { setTimeout(r, 50); });
  fsExpect(vm.runInContext('galleryItems.length', sandbox) === 2
    && vm.runInContext('galleryHasMore', sandbox) === false,
    'halaman galeri sebagian duplikat hanya menambah yang baru');
  snapshotDone = true;
}
runSnapshotTests().catch(function (e) {
  console.error('FAIL: tes snapshot/SSE melempar: ' + (e && e.message));
  process.exit(1);
});

// --- Probe negatif server palsu (issue #1712) ---
// Buktikan FakeXHR benar-benar MENOLAK — bukan cuma mengklaim —
// sebelum alur happy-path berjalan. Probe ditandai `probe: true`
// supaya vonis di bawah tak menghitungnya sebagai upload nyata.
// Satu XHR mentah lewat FakeXHR, kembalikan { status, text }.
function xhrOnce(method, url, body) {
  return new Promise((resolve) => {
    const x = new FakeXHR();
    x._probe = true;
    x.open(method, url);
    x.onload = function () { resolve({ status: x.status, text: x.responseText }); };
    x.onerror = function () { resolve({ status: 0, text: '' }); };
    x.send(body || null);
  });
}
async function runNegativeProbes() {
  // 1. Tanpa cookie sesi -> 401 + ok:false.
  const savedCookie = sandbox.document.cookie;
  sandbox.document.cookie = '';
  let r = await xhrOnce('POST', '/api/upload?name=t.bin&id=abcdef01&chunk=0&chunks=1&offset=0', { size: 1, data: 'x' });
  fsExpect(r.status === 401 && JSON.parse(r.text).ok === false,
    'server palsu menolak upload tanpa cookie sesi (401, dapat ' + r.status + ')');
  sandbox.document.cookie = savedCookie;
  // 2. Chunk di luar rentang -> ok:false 'Invalid chunk index'.
  r = await xhrOnce('POST', '/api/upload?name=t.bin&id=abcdef01&chunk=9&chunks=3&offset=0', { size: 1, data: 'x' });
  fsExpect(r.status === 200 && JSON.parse(r.text).ok === false,
    'server palsu menolak chunk di luar rentang (dapat ' + r.text + ')');
  // 3. ID tak valid (traversal) -> ok:false 'Invalid upload id'.
  r = await xhrOnce('POST', '/api/upload?name=t.bin&id=' + encodeURIComponent('../x') + '&chunk=0&chunks=1&offset=0', { size: 1, data: 'x' });
  fsExpect(r.status === 200 && JSON.parse(r.text).ok === false,
    'server palsu menolak id upload tak valid (dapat ' + r.text + ')');
  // 4. Token verify salah -> ok:false (bukan ok:true).
  r = await xhrOnce('GET', '/api/upload_verify?id=abcdef01&verify=salah', null);
  fsExpect(r.status === 200 && JSON.parse(r.text).ok === false,
    'server palsu menolak token verify yang salah (dapat ' + r.text + ')');
  // 5. Cookie dengan nama mirip tak boleh lolos sebagai dm_pin.
  sandbox.document.cookie = 'xdm_pin=smoke-test-secret';
  r = await xhrOnce('POST', '/api/upload?name=t.bin&id=abcdef01&chunk=0&chunks=1&offset=0', { size: 1, data: 'x' });
  fsExpect(r.status === 401 && JSON.parse(r.text).ok === false,
    'cookie xdm_pin tidak boleh lolos sebagai dm_pin (dapat ' + r.status + ')');
  sandbox.document.cookie = savedCookie;
  // 6. Semantik offset (issue #1800): chunk 0 sah (offset 0, 10 byte)
  // diterima; chunk 1 ber-offset melampaui akumulasi (999 > 10)
  // ditolak seperti server menolak lubang sparse.
  r = await xhrOnce('POST', '/api/upload?name=p.bin&id=probe001&chunk=0&chunks=3&offset=0', { size: 10, data: 'xxxxxxxxxx' });
  fsExpect(r.status === 200 && JSON.parse(r.text).ok === true,
    'server palsu menerima chunk 0 ber-offset 0 (dapat ' + r.text + ')');
  r = await xhrOnce('POST', '/api/upload?name=p.bin&id=probe001&chunk=1&chunks=3&offset=999', { size: 10, data: 'xxxxxxxxxx' });
  fsExpect(r.status === 200 && JSON.parse(r.text).ok === false,
    'server palsu menolak offset melampaui akumulasi byte (dapat ' + r.text + ')');
  // 7. Ikatan sesi (issue #1800/#1575): chunk susulan dengan nama
  // lain dari chunk pertama id yang sama ditolak walau offset benar.
  r = await xhrOnce('POST', '/api/upload?name=belok.bin&id=probe001&chunk=1&chunks=3&offset=10', { size: 10, data: 'xxxxxxxxxx' });
  fsExpect(r.status === 200 && JSON.parse(r.text).ok === false &&
    JSON.parse(r.text).error === 'Upload session mismatch',
    'server palsu menolak chunk yang membelokkan nama sesi (dapat ' + r.text + ')');
  // 8. Rute membelok (issue #2401): POST ke rute mirip dan GET
  // ke rute upload wajib 404, bukan diperlakukan upload/verify.
  r = await xhrOnce('POST', '/api/upload_evil?name=t.bin&id=abcdef01&chunk=0&chunks=1&offset=0', { size: 1, data: 'x' });
  fsExpect(r.status === 404 && JSON.parse(r.text).ok === false,
    'server palsu menolak rute POST membelok (dapat ' + r.status + ')');
  r = await xhrOnce('GET', '/api/upload?id=abcdef01&verify=x', null);
  fsExpect(r.status === 404 && JSON.parse(r.text).ok === false,
    'server palsu menolak GET ke rute upload (dapat ' + r.status + ')');
  // 9. Ikatan sesi path/chunks membelok (issue #2401).
  r = await xhrOnce('POST', '/api/upload?name=p.bin&path=' + encodeURIComponent('f:/x') + '&id=probe001&chunk=1&chunks=3&offset=10', { size: 10, data: 'xxxxxxxxxx' });
  fsExpect(JSON.parse(r.text).ok === false && JSON.parse(r.text).error === 'Upload session mismatch',
    'server palsu menolak chunk yang membelokkan path sesi (dapat ' + r.text + ')');
  r = await xhrOnce('POST', '/api/upload?name=p.bin&id=probe001&chunk=1&chunks=4&offset=10', { size: 10, data: 'xxxxxxxxxx' });
  fsExpect(JSON.parse(r.text).ok === false && JSON.parse(r.text).error === 'Upload session mismatch',
    'server palsu menolak chunk yang membelokkan jumlah chunks sesi (dapat ' + r.text + ')');
  // 10. Verify sebelum chunk terakhir: token chunk 0 bukan token
  // finalisasi, wajib ditolak.
  r = await xhrOnce('GET', '/api/upload_verify?id=probe001&verify=verify-probe001-0', null);
  fsExpect(JSON.parse(r.text).ok === false,
    'server palsu menolak verify sebelum chunk terakhir (dapat ' + r.text + ')');
  // 11. Single-shot chunk -1 (issue #2401): body kosong ditolak;
  // body sah diterima tanpa token verify/pending.
  r = await xhrOnce('POST', '/api/upload?name=s.bin&id=single01&chunk=-1&chunks=1', { size: 0, data: '' });
  fsExpect(JSON.parse(r.text).ok === false,
    'server palsu menolak single-shot body kosong (dapat ' + r.text + ')');
  r = await xhrOnce('POST', '/api/upload?name=s.bin&id=single01&chunk=-1&chunks=1', { size: 3, data: 'abc' });
  const single = JSON.parse(r.text);
  fsExpect(single.ok === true && !single.verify && !single.pending,
    'single-shot sah tanpa token verify (dapat ' + r.text + ')');
}

// Reset state agar tes upload di bawah tidak terpengaruh
vm.runInContext('fsPath = ""; fsBackStack.length = 0;', sandbox);

// 1 file kecil (1 chunk) + 1 file besar multi-chunk.
// Isi deterministik per posisi byte (issue #1712): dulu `slice`
// hanya mengembalikan `{ size }` sehingga server palsu tak pernah
// memeriksa ISI chunk — chunk 0 yang dikirim berulang atau slice
// dengan rentang salah tetap lolos. Isi dibangkitkan LCG
// deterministik (issue #2402): pola lama `33 + (i % 94)`
// berperiode 94, sehingga slice yang bergeser tepat kelipatan
// 94 byte menghasilkan data identik dan korupsi offset itu
// tak terlihat. LCG tak berperiode pendek; vonis membandingkan
// byte-per-byte hasil rakitan dengan isi asli.
function makeTestFile(name, size) {
  let content = '';
  let seed = 0x12345678;
  for (let i = 0; i < size; i++) {
    seed = (Math.imul(seed, 1103515245) + 12345) & 0x7fffffff;
    content += String.fromCharCode(33 + (seed % 94));
  }
  return {
    name: name, size: size, webkitRelativePath: '',
    content: content,
    slice: function (s, e) { return { size: e - s, data: content.slice(s, e) }; }
  };
}
const testFiles = {
  'a.txt': makeTestFile('a.txt', 1000),
  'b.bin': makeTestFile('b.bin', 5 * 1024 * 1024 + 12345)
};

function startUploadFlow() {
  // Jalur error (issue #2336): progres+putus jaringan pada chunk
  // pertama a.txt, timeout pada b.bin chunk 0, 500 lalu non-JSON
  // pada chunk berikutnya — semua wajib di-retry sampai selesai.
  faultQueue.push('progress', 'error', 'timeout', '500', 'nonjson', 'abort');
  const jobs = sandbox.fsUploadJobsFrom([testFiles['a.txt'], testFiles['b.bin']]);

  try {
    sandbox.startFsUpload(jobs);
} catch (e) {
  console.error('FAIL: startFsUpload melempar: ' + (e && e.message));
  process.exit(1);
}

// Vonis menunggu SINYAL selesai, bukan jendela tetap 200 ms (issue
// #1091): polling singkat menilai begitu pesan Done muncul, dengan
// batas keras 5 detik untuk vonis gagal — runner CI yang terbebani
// tak lagi gagal palsu, dan runner cepat tak membayar 200 ms penuh.
const verdictDeadline = Date.now() + 15000;
const verdictTimer = setInterval(() => {
  const doneMsg = msgs.some((m) => m.text.indexOf('Done: 2 files uploaded') === 0);
  if (!(doneMsg && snapshotDone) && Date.now() < verdictDeadline) return;
  clearInterval(verdictTimer);
  verdict();
}, 25);
}

// Probe negatif jalan DULU (server palsu harus menolak), baru alur
// happy-path. Bila probe gagal, fsExpect sudah exit(1) di dalamnya.
runNegativeProbes().then(startUploadFlow).catch(function (e) {
  console.error('FAIL: probe negatif melempar: ' + (e && e.message));
  process.exit(1);
});

function verdict() {
  if (!snapshotDone) {
    console.error('FAIL: tes snapshot/SSE belum selesai dalam batas waktu');
    process.exit(1);
  }
  const faultReqs = requests.filter((r) => r.fault && r.fault !== 'progress');
  if (faultReqs.length !== 5 || progressFired < 1) {
    console.error('FAIL: jalur error tak tereksekusi (fault=' + faultReqs.length +
      ', progress=' + progressFired + ')');
    process.exit(1);
  }
  const uploads = requests.filter((r) => r.method === 'POST' && new URL(r.url, 'http://x').pathname === '/api/upload' && !r.probe && (!r.fault || r.fault === 'progress'));
  const csrfReady = uploads.every((r) => r.headers['X-Requested-With'] === 'XMLHttpRequest');
  // Auth (issue #1712): tiap POST upload WAJIB membawa cookie sesi
  // dm_pin yang valid — browser melampirkannya otomatis; vonis lama
  // tak pernah memeriksa, jadi klien yang kehilangan sesi pun hijau.
  const authReady = uploads.every((r) => cookieValue(r.headers['Cookie'], 'dm_pin') === 'smoke-test-secret');
  const okDone = msgs.some((m) => m.text.indexOf('Done: 2 files uploaded') === 0);
  const failMsg = msgs.find((m) => m.text.indexOf('Upload failed to start') === 0);
  // Pesan error fsMsg apa pun menggagalkan vonis (issue #2403):
  // dulu spy mencatat isErr tetapi vonis hanya memeriksa awalan
  // Done/Upload failed to start, jadi error di tengah (mis. satu
  // berkas gagal) yang muncul bersama Done tetap hijau.
  const errMsgs = msgs.filter((m) => m.isErr);
  if (errMsgs.length) {
    console.error('FAIL: pesan error fsMsg muncul: ' +
      errMsgs.map((m) => m.text).join(' | '));
    process.exit(1);
  }
  if (!uploads.length) {
    console.error('FAIL: tidak ada request /api/upload' + (failMsg ? ' — ' + failMsg.text : ''));
    process.exit(1);
  }
  if (!okDone) {
    console.error('FAIL: upload tidak selesai (tidak ada pesan Done)');
    process.exit(1);
  }
  if (!csrfReady) {
    console.error('FAIL: upload POST tidak membawa header anti-CSRF');
    process.exit(1);
  }
  if (!authReady) {
    console.error('FAIL: upload POST tidak membawa cookie sesi dm_pin yang valid');
    process.exit(1);
  }
  // Aseri urutan/identitas chunk + verify per berkas (issue #1070):
  // vonis lama hanya menghitung POST dan pesan Done, jadi regresi
  // yang mengirim chunk 0 berulang / salah urut / id tertukar antar
  // berkas tetap lulus walau server nyata merakit berkas korup.
  const CHUNK = (() => { try { return vm.runInContext('UPLOAD_CHUNK', sandbox); } catch (e) { return 2 * 1024 * 1024; } })();
  const expectSize = { 'a.txt': 1000, 'b.bin': 5 * 1024 * 1024 + 12345 };
  const expectContent = { 'a.txt': testFiles['a.txt'].content, 'b.bin': testFiles['b.bin'].content };
  const byId = {};
  uploads.forEach((r, i) => {
    const u = new URL(r.url, 'http://x');
    const id = u.searchParams.get('id');
    (byId[id] = byId[id] || []).push({ r, i, u });
  });
  const ids = Object.keys(byId);
  if (ids.length !== 2) {
    console.error('FAIL: diharapkan 2 id upload berbeda, dapat ' + ids.length);
    process.exit(1);
  }
  for (const id of ids) {
    const list = byId[id];
    const name = list[0].u.searchParams.get('name');
    const chunks = parseInt(list[0].u.searchParams.get('chunks'), 10);
    const wantChunks = Math.ceil(expectSize[name] / CHUNK);
    if (chunks !== wantChunks || list.length !== chunks) {
      console.error('FAIL: ' + name + ': jumlah chunk ' + list.length + '/' + chunks + ', diharapkan ' + wantChunks);
      process.exit(1);
    }
    let sum = 0;
    let assembled = '';
    list.forEach((e, k) => {
      const ci = parseInt(e.u.searchParams.get('chunk'), 10);
      const off = parseInt(e.u.searchParams.get('offset'), 10);
      if (ci !== k) {
        console.error('FAIL: ' + name + ': chunk ke-' + k + ' berlabel ' + ci + ' (duplikat/salah urut)');
        process.exit(1);
      }
      if (off !== ci * CHUNK) {
        console.error('FAIL: ' + name + ': offset chunk ' + ci + ' = ' + off + ', diharapkan ' + (ci * CHUNK));
        process.exit(1);
      }
      if (e.u.searchParams.get('name') !== name || e.u.searchParams.get('id') !== id) {
        console.error('FAIL: ' + name + ': identitas chunk tidak konsisten dalam satu id');
        process.exit(1);
      }
      const wantSize = ci === chunks - 1 ? expectSize[name] - ci * CHUNK : CHUNK;
      if (e.r.bodySize !== wantSize) {
        console.error('FAIL: ' + name + ': ukuran chunk ' + ci + ' = ' + e.r.bodySize + ', diharapkan ' + wantSize);
        process.exit(1);
      }
      // Isi chunk (issue #1712): byte yang dikirim chunk ini WAJIB sama
      // dengan potongan isi asli pada offset itu — chunk 0 yang dikirim
      // berulang atau slice dengan rentang salah kini tertangkap walau
      // ukuran dan labelnya benar.
      const wantData = expectContent[name].slice(off, off + e.r.bodySize);
      if (e.r.bodyData !== wantData) {
        console.error('FAIL: ' + name + ': isi chunk ' + ci + ' tidak cocok dengan isi asli pada offset ' + off);
        process.exit(1);
      }
      sum += e.r.bodySize;
      assembled += e.r.bodyData;
    });
    if (sum !== expectSize[name]) {
      console.error('FAIL: ' + name + ': total byte ' + sum + ' != ukuran berkas ' + expectSize[name]);
      process.exit(1);
    }
    if (assembled !== expectContent[name]) {
      console.error('FAIL: ' + name + ': rakitan chunk tidak sama dengan isi berkas asli');
      process.exit(1);
    }
    // Tepat satu GET upload_verify per berkas, membawa token dari
    // respons chunk terakhir, dan terjadi SESUDAH chunk terakhir.
    const vers = requests.map((r, i) => ({ r, i })).filter((e) =>
      !e.r.probe && e.r.method === 'GET' && new URL(e.r.url, 'http://x').pathname === '/api/upload_verify' &&
      new URL(e.r.url, 'http://x').searchParams.get('id') === id);
    if (vers.length !== 1) {
      console.error('FAIL: ' + name + ': GET upload_verify terjadi ' + vers.length + 'x, diharapkan 1x');
      process.exit(1);
    }
    const vtok = new URL(vers[0].r.url, 'http://x').searchParams.get('verify');
    if (vtok !== 'verify-' + id + '-' + (chunks - 1)) {
      console.error('FAIL: ' + name + ': token verify ' + vtok + ' bukan token chunk terakhir');
      process.exit(1);
    }
    if (vers[0].i < list[list.length - 1].i) {
      console.error('FAIL: ' + name + ': verify terjadi sebelum chunk terakhir terkirim');
      process.exit(1);
    }
    if (cookieValue(vers[0].r.headers['Cookie'], 'dm_pin') !== 'smoke-test-secret') {
      console.error('FAIL: ' + name + ': GET upload_verify tidak membawa cookie sesi dm_pin yang valid');
      process.exit(1);
    }
  }
  console.log('SMOKE OK: upload 2 file selesai (' + uploads.length + ' chunk POST terotentikasi dm_pin, isi byte terverifikasi; jalur error/retry/progres/SSE-onerror ikut dinilai)');
  process.exit(0);
}
