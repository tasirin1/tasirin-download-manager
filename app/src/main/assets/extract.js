// Skrip grab URL video WebExtractActivity (sumber readable & legal).
// Sengaja TIDAK di-inline di dex dan TIDAK di-minify satu baris:
// blob skrip terpaket memicu heuristik antivirus (Wacatac) + Play Protect.
// Dievaluasi via evaluateJavascript; wajib ekspresi yang mengembalikan
// string JSON {src,title,hasVideo,hasBlob,episodes}.
(function(){try{
var docs=[document];
try{for(var fi=0;fi<window.frames.length&&fi<20;fi++){
try{var fd=window.frames[fi].document;if(fd)docs.push(fd);}catch(fe){}}}catch(ie){}
function abs(u){try{if(u.indexOf('//')===0)return location.protocol+u;
return new URL(u,location.href).href;}catch(e){return u;}}
var mp4=[],seenMp4={},hasVideo=false;
// Plafon kandidat (issue #2609): hasil akhir hanya src pertama,
// jadi 200 kandidat jauh di atas kebutuhan; tanpa plafon halaman
// berisi puluhan ribu tautan .mp4 membangun larik raksasa dan
// dedup indexOf per entri bersifat kuadratik di WebView.
var MAX_CANDIDATES=200;
window.__hhBlob=false;
function collect(u){u=(u||'').trim();if(!u||u.length>8192)return;
// Penanda blob dicek PERTAMA dari nilai mentah (issue #1520): blob:
// bukan http, dan abs() atasnya tidak boleh mengubah penanda ini.
if(u.indexOf('blob:')===0){window.__hhBlob=true;return;}
if(mp4.length>=MAX_CANDIDATES)return;
// Absolutkan DULU baru nilai gerbang skema (issue #1520): nilai
// atribut mentah (data-src/data-video/og:video/...) bisa relatif
// atau berskema kapital ("HTTPS://...") -- keduanya gugur diam-diam
// bila gerbang peka huruf berjalan sebelum abs(). Pola yang sama
// dengan jalur link (issue #1472) yang sudah abs() lebih dulu.
u=abs(u);
// #2353: skema persis http:// atau https:// (httpsevil:// gugur).
if(!/^https?:\/\//i.test(u))return;
if(/\.m3u8/i.test(u))return;
if(!seenMp4[u]){seenMp4[u]=1;mp4.push(u);}}
// Anggaran periksa elemen (issue #2721): plafon kandidat hanya
// berhenti bila kandidat DITERIMA; halaman berisi elemen sangat
// banyak yang semuanya ditolak dulu dipindai penuh tiap polling.
var examined=0;
docs.forEach(function(doc){try{
var vs=doc.getElementsByTagName('video');
for(var i=0;i<vs.length&&mp4.length<MAX_CANDIDATES&&examined<10000;i++){examined++;hasVideo=true;
var v=vs[i];
if(v.currentSrc&&v.currentSrc.indexOf('blob:')!==0)collect(v.currentSrc);
else if(v.currentSrc)window.__hhBlob=true;
collect(v.src);collect(v.getAttribute('data-src'));
collect(v.getAttribute('data-video'));}
var ss=doc.getElementsByTagName('source');
for(var j=0;j<ss.length&&mp4.length<MAX_CANDIDATES&&examined<10000;j++){examined++;collect(ss[j].src);
collect(ss[j].getAttribute('data-src'));}
var m=doc.querySelector('meta[property="og:video"]');
if(m)collect(m.content);
var t=doc.querySelector('meta[name="twitter:player:stream"],meta[property="twitter:player:stream"]');
if(t)collect(t.content);
var ls=doc.getElementsByTagName('link');
for(var k=0;k<ls.length&&mp4.length<MAX_CANDIDATES&&examined<10000;k++){examined++;var hr=ls[k].getAttribute('href')||'';
// Samakan dengan jalur lain (issue #1472): regex tak peka huruf
// (".MP4" tak terlewat) dan href diabsolutkan lebih dulu — atribut
// href mentah bisa relatif sehingga collect() yang menuntut awalan
// http selalu menggugurkannya, tidak seperti jalur episode/bucket2.
if(/\.mp4/i.test(hr))collect(abs(hr));}
}catch(e){}});
var mp42=[],seenMp42={};
function bucket2(u){if(mp42.length>=MAX_CANDIDATES)return;
u=abs((u||'').trim());if(u.length>8192||!/^https?:\/\//i.test(u))return;
if(/\.m3u8/i.test(u))return;
if(!seenMp42[u]){seenMp42[u]=1;mp42.push(u);}}
// Serialisasi innerHTML penuh (s.d. 1 MB) + replace global + 2 regex
// global adalah bagian termahal skrip ini (issue #1440): hasilnya
// di-cache di window dan hanya dihitung ulang bila DOM berubah sejak
// pemindaian terakhir. MutationObserver dipasang sekali pada evaluasi
// pertama dan hanya menandai cache kotor; halaman diam (kasus umum
// selama jendela polling) melewati serialisasi sama sekali.
// Atribut SENGAJA tidak diamati (issue #1468): halaman video yang
// hidup mengubah atribut terus-menerus (kelas/gaya/status pemain),
// sehingga cache hampir selalu kotor dan manfaat #1440 hilang.
// Kandidat sungguhan tetap terdeteksi: node baru (childList) dan
// teks skrip/JSON yang berubah (characterData) menandai kotor, dan
// elemen media (video/source/meta/link) memang dipindai langsung
// dari DOM pada setiap evaluasi, di luar cache ini.
// Cache hidup di halaman tak tepercaya (issue #2721): halaman bisa
// memasang __extractScanCache racunan sebelum evaluasi pertama.
// Cache sah hanya yang dibuat skrip ini — properti tak bisa ditulis
// ulang (deskriptor non-writable) dan bentuknya persis; selain itu
// dibuang dan dibuat ulang. Isi urls tetap divalidasi ulang di
// jalur bersih di bawah, jadi racunan yang meniru deskriptor pun
// tak bisa menyuntikkan skema/.m3u8/URL kepanjangan.
// Properti terkunci tetapi bentuknya tak sah, atau cache sah yang
// di-freeze halaman sesudahnya (issue #2791), tak bisa diganti di
// nama yang sama: skrip pindah ke nama cadangan sekali, bukan
// membuat MutationObserver baru dan memindai innerHTML ulang pada
// setiap polling. Bila nama cadangan pun terkunci tak sah/beku,
// evaluasi berjalan tanpa cache dan tanpa pengamat baru — hasil
// tetap segar, pengamat tak menumpuk.
function cacheSah(c,desc){
if(!c||typeof c!=='object'||typeof c.dirty!=='boolean'||
!Array.isArray(c.urls)||c.urls.length>MAX_CANDIDATES||
!desc||desc.writable!==false||desc.configurable!==false)return false;
try{if(Object.isFrozen(c))return false;
var dd=Object.getOwnPropertyDescriptor(c,'dirty');
var du=Object.getOwnPropertyDescriptor(c,'urls');
// Deskriptor accessor tak punya writable (undefined), jadi cek
// writable===false saja meloloskan getter dirty selalu false /
// urls selalu kosong ber-setter no-op yang membekukan hasil
// (issue #2852): wajib deskriptor data yang bisa ditulis.
if(!dd||!('value' in dd)||dd.writable!==true)return false;
if(!du||!('value' in du)||du.writable!==true)return false;
}catch(e){return false;}
return true;}
function cacheTerkunci(desc){
return !!desc&&desc.writable===false&&desc.configurable===false;}
var namaCache='__extractScanCache';
var scanCache=window[namaCache];
var cacheDesc=null;
try{cacheDesc=Object.getOwnPropertyDescriptor(window,namaCache);}catch(e){}
if(!cacheSah(scanCache,cacheDesc)&&cacheTerkunci(cacheDesc)){
namaCache='__extractScanCacheCadangan';
scanCache=window[namaCache];
cacheDesc=null;
try{cacheDesc=Object.getOwnPropertyDescriptor(window,namaCache);}catch(e){}
}
if(!cacheSah(scanCache,cacheDesc)){
scanCache={dirty:true,urls:[]};
if(!cacheTerkunci(cacheDesc)){
try{Object.defineProperty(window,namaCache,
{value:scanCache,writable:false,configurable:false});}
catch(e){try{window[namaCache]=scanCache;}catch(e2){}}
// Pengamat hanya dipasang bila cache benar-benar terpasang sah;
// pemasangan yang gagal senyap tak boleh menumpuk pengamat pada
// tiap polling (issue #2791).
var descBaru=null;
try{descBaru=Object.getOwnPropertyDescriptor(window,namaCache);}catch(e){}
if(cacheSah(window[namaCache],descBaru)){
var cacheBaru=scanCache;
try{new MutationObserver(function(){cacheBaru.dirty=true;}).observe(
document.documentElement,
{subtree:true,childList:true,characterData:true});}catch(e){}
}
}
}
if(scanCache.dirty){
scanCache.dirty=false;
var h='';
try{h=document.documentElement.innerHTML.slice(0,1000000).replace(/\\\//g,'/');}catch(e){}
// Rentang regex dibatasi + exec berhenti di plafon kandidat
// (issue #2609): pola tak terbatas kuadratik pada innerHTML
// berisi banyak file:"https:// tanpa .mp4/kutip penutup, dan
// match() global membangun semua kecocokan sebelum plafon mana pun.
var fmRe=/(?:file|src|source)\s{0,64}:\s{0,64}["'](https?:[^"']{1,2048}?\.(?:mp4)[^"']{0,2048})["']/gi;
var fm;
while(mp42.length<MAX_CANDIDATES&&(fm=fmRe.exec(h))!==null){bucket2(fm[1]);}
var aRe=/https?:\/\/[^\s"'<>]{1,512}?\.mp4[^\s"'<>]{0,2048}/gi;
var am;
while(mp42.length<MAX_CANDIDATES&&(am=aRe.exec(h))!==null){bucket2(am[0]);}
scanCache.urls=mp42.slice(0);
}else{
// Validasi ulang tiap URL cache (issue #2721) lewat gerbang yang
// sama dengan hasil pindai segar, plus wajib .mp4 seperti sumber
// regex-nya: cache racunan tak mengembalikan URL arbitrer.
for(var ci=0;ci<scanCache.urls.length;ci++){
var cu=scanCache.urls[ci];
if(typeof cu==='string'&&/\.mp4/i.test(cu))bucket2(cu);}
}
mp4=mp4.concat(mp42);
var src=mp4.length>0?mp4[0]:'';
var eps=[],seenEps={};
docs.forEach(function(doc){try{
var links=doc.getElementsByTagName('a');
for(var n=0;n<links.length&&n<10000&&eps.length<50;n++){
var a=links[n];var href=a.getAttribute('href')||'';if(!href)continue;
var u=abs(href.trim());if(u.length>8192||!/^https?:\/\//i.test(u))continue;
var host='';try{host=new URL(u).hostname;}catch(e){continue;}
if(host!==location.hostname)continue;
if(u===location.href)continue;
if(u.indexOf('/watch/')<0)continue;
if(seenEps[u])continue;seenEps[u]=1;
var t=(((a.textContent||'').trim().replace(/\s+/g,' ').slice(0,80))||u.split('/').filter(Boolean).pop()||'').slice(0,512);
eps.push({url:u,title:t});}
}catch(e){}});
return JSON.stringify({src:src,title:(document.title||'').slice(0,512),
hasVideo:(hasVideo||window.__hhBlob===true),hasBlob:(window.__hhBlob===true),episodes:eps});
}catch(e){return JSON.stringify({src:'',title:'',hasVideo:false,hasBlob:false,episodes:[]});}})()
