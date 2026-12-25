// Smoke test extract.js (issue #2721): cache racunan halaman dan
// plafon periksa elemen. Tanpa dependensi, cukup Node builtin.
// Dipanggil dari scripts/prepare_remote.py --check, di gerbang
// DM_SKIP_UPLOAD_SMOKE yang sama (skrip PR tak dieksekusi di job
// verify pull_request_target).
'use strict';
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SRC = path.resolve(
  __dirname, '..', 'app', 'src', 'main', 'assets', 'extract.js');
const kode = fs.readFileSync(SRC, 'utf8');

function buatDunia(opsi) {
  const elemen = opsi.elemen || {};
  let html = opsi.html || '';
  let bacaHtml = 0;
  let pengamat = 0;
  const documentElement = {};
  Object.defineProperty(documentElement, 'innerHTML', {
    get() { bacaHtml++; return html; },
  });
  const doc = {
    title: 'uji',
    documentElement,
    getElementsByTagName: (nama) => elemen[nama] || [],
    querySelector: () => null,
  };
  const window = { frames: opsi.frames || [] };
  if (opsi.cache) window.__extractScanCache = opsi.cache;
  const konteks = {
    window,
    document: doc,
    location: {
      protocol: 'https:', href: 'https://contoh.test/watch/1',
      hostname: 'contoh.test',
    },
    URL,
    MutationObserver: class {
      constructor() { pengamat++; }
      observe() {}
    },
    JSON,
  };
  konteks.globalThis = konteks;
  vm.createContext(konteks);
  return {
    konteks, window,
    stats: () => ({ bacaHtml, pengamat }),
    setHtml: (baru) => { html = baru; },
  };
}

function jalankan(opsi) {
  const { konteks, window } = buatDunia(opsi);
  const hasil = JSON.parse(vm.runInContext(kode, konteks));
  return { hasil, window, konteks };
}

let gagal = 0;
function harap(nama, kondisi) {
  if (!kondisi) { console.error('FAIL: ' + nama); gagal++; }
}

// Cache racunan bentuk sah tetapi bukan buatan skrip: URL arbitrer
// tak boleh jadi src; pindai segar dari DOM yang menentukan.
let r = jalankan({
  cache: { dirty: false, urls: ['https://jahat.test/x.mp4'] },
  html: '<a href="https://cdn.test/nyata.mp4">v</a>',
});
harap('cache racunan ditolak', r.hasil.src === 'https://cdn.test/nyata.mp4');

// Cache racunan meniru deskriptor: isi tetap divalidasi ulang
// (skema jahat, .m3u8, dan bukan .mp4 gugur).
{
  const { konteks, window } = buatDunia({ html: '' });
  Object.defineProperty(window, '__extractScanCache', {
    value: {
      dirty: false,
      urls: ['javascript:alert(1)', 'https://jahat.test/x.m3u8',
             'https://jahat.test/tanpa-ekstensi'],
    },
    writable: false, configurable: false,
  });
  const hasil = JSON.parse(vm.runInContext(kode, konteks));
  harap('isi cache divalidasi ulang', hasil.src === '');
}

// Cache sah buatan skrip dipakai pada evaluasi kedua.
{
  const { konteks } = buatDunia({
    html: '<a href="https://cdn.test/nyata.mp4">v</a>',
  });
  const pertama = JSON.parse(vm.runInContext(kode, konteks));
  const kedua = JSON.parse(vm.runInContext(kode, konteks));
  harap('cache sah tetap bekerja',
        pertama.src === 'https://cdn.test/nyata.mp4'
        && kedua.src === pertama.src);
}

// Plafon periksa: 50.000 elemen video yang semuanya ditolak tak
// dipindai penuh; getAttribute dihitung.
{
  let diperiksa = 0;
  const videos = Array.from({ length: 50000 }, () => ({
    currentSrc: '', src: '',
    getAttribute: () => { diperiksa++; return null; },
  }));
  jalankan({ elemen: { video: videos }, html: '' });
  harap('plafon periksa elemen', diperiksa <= 20000);
}

// Cache terkunci bentuk tak sah (issue #2791): pindah ke nama
// cadangan sekali — satu pengamat, satu pindai innerHTML selama
// lima polling, hasil tetap benar.
{
  const dunia = buatDunia({
    html: '<a href="https://cdn.test/nyata.mp4">v</a>',
  });
  Object.defineProperty(dunia.window, '__extractScanCache', {
    value: 'racun', writable: false, configurable: false,
  });
  let src = '';
  for (let i = 0; i < 5; i++) {
    src = JSON.parse(vm.runInContext(kode, dunia.konteks)).src;
  }
  const s = dunia.stats();
  harap('cache terkunci tak sah pindah cadangan',
        src === 'https://cdn.test/nyata.mp4'
        && s.pengamat === 1 && s.bacaHtml === 1);
}

// Cache sah yang di-freeze halaman (issue #2791): hasil tak
// membeku basi; cache cadangan mengambil alih dan sesudahnya
// bersih tanpa pindai ulang.
{
  const dunia = buatDunia({
    html: '<a href="https://cdn.test/a.mp4">v</a>',
  });
  const pertama = JSON.parse(vm.runInContext(kode, dunia.konteks));
  Object.freeze(dunia.window.__extractScanCache);
  dunia.setHtml('<a href="https://cdn.test/b.mp4">v</a>');
  const kedua = JSON.parse(vm.runInContext(kode, dunia.konteks));
  const ketiga = JSON.parse(vm.runInContext(kode, dunia.konteks));
  const s = dunia.stats();
  harap('cache beku tak membekukan hasil',
        pertama.src === 'https://cdn.test/a.mp4'
        && kedua.src === 'https://cdn.test/b.mp4'
        && ketiga.src === kedua.src
        && s.pengamat === 2 && s.bacaHtml === 2);
}

// Kedua nama terkunci tak sah: tanpa cache dan tanpa pengamat
// baru, hasil tetap segar tiap evaluasi.
{
  const dunia = buatDunia({
    html: '<a href="https://cdn.test/nyata.mp4">v</a>',
  });
  for (const nama of ['__extractScanCache',
                      '__extractScanCacheCadangan']) {
    Object.defineProperty(dunia.window, nama, {
      value: 42, writable: false, configurable: false,
    });
  }
  let src = '';
  for (let i = 0; i < 3; i++) {
    src = JSON.parse(vm.runInContext(kode, dunia.konteks)).src;
  }
  harap('kedua nama terkunci tanpa pengamat menumpuk',
        src === 'https://cdn.test/nyata.mp4'
        && dunia.stats().pengamat === 0);
}

// Cache ber-accessor dirty/urls (issue #2852): deskriptor
// accessor tak punya writable, jadi cache racunan getter selalu
// false/kosong ber-setter no-op dulu dinilai sah dan membekukan
// hasil basi/kosong permanen. Kini ditolak dan pindah cadangan.
for (const bentuk of ['dirty', 'urls']) {
  const dunia = buatDunia({
    html: '<a href="https://cdn.test/nyata.mp4">v</a>',
  });
  const cache = bentuk === 'dirty'
    ? { urls: ['https://basi.test/lama.mp4'] }
    : { dirty: true };
  Object.defineProperty(cache, bentuk, {
    get: () => (bentuk === 'dirty' ? false : []),
    set: () => {},
  });
  Object.defineProperty(dunia.window, '__extractScanCache', {
    value: cache, writable: false, configurable: false,
  });
  const srcs = [];
  for (let i = 0; i < 3; i++) {
    srcs.push(JSON.parse(vm.runInContext(kode, dunia.konteks)).src);
  }
  harap('cache accessor ' + bentuk + ' tak membekukan hasil',
        srcs.every((s) => s === 'https://cdn.test/nyata.mp4')
        && dunia.stats().pengamat === 1
        && dunia.stats().bacaHtml === 1);
}

if (gagal) process.exit(1);
console.log('SMOKE OK: extract.js cache + plafon periksa');
