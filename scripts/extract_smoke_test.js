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
  const doc = {
    title: 'uji',
    documentElement: { innerHTML: opsi.html || '' },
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
    MutationObserver: class { observe() {} },
    JSON,
  };
  konteks.globalThis = konteks;
  vm.createContext(konteks);
  return { konteks, window };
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

if (gagal) process.exit(1);
console.log('SMOKE OK: extract.js cache + plafon periksa');
