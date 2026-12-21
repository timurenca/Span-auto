'use strict';
{
const VERSION = '0.5.2';
const $ = s => document.querySelector(s);
const esc = v => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const norm = s => String(s ?? '').toLowerCase().replace(/ё/g, 'е').replace(/\(.*?\)/g, ' ').replace(/[^a-zа-я0-9ñáéíóúü ]/gi, ' ').replace(/\s+/g, ' ').trim();
const toast = (m, ms = 2600) => { const t = document.createElement('div'); t.className = 'toast'; t.textContent = m; document.body.append(t); setTimeout(() => t.remove(), ms); };
const st = m => { $('#st').textContent = m; };

/* ---------- native Android (Capacitor) ---------- */
const CAP = window.Capacitor, NATIVE = !!(CAP && CAP.isNativePlatform && CAP.isNativePlatform());
const PL = NATIVE ? CAP.Plugins : {};
const hashId = s => { let h = 7; for (const ch of String(s)) h = (h * 31 + ch.charCodeAt(0)) | 0; return Math.abs(h) % 2000000000; };
async function scheduleNative() {
  if (!NATIVE || !PL.LocalNotifications) return;
  const LN = PL.LocalNotifications;
  try {
    const perm = await LN.checkPermissions(); if (perm.display !== 'granted') { const r = await LN.requestPermissions(); if (r.display !== 'granted') return; }
    const pend = await LN.getPending(); if (pend.notifications.length) await LN.cancel({ notifications: pend.notifications.map(n => ({ id: n.id })) });
    const now = Date.now(), list = [];
    for (const x of rems) {
      const ri = remInfo(x); if (ri.off || !ri.next || /пример/i.test(Object.values(x).join(' '))) continue;
      let at = new Date(ri.next); at.setDate(at.getDate() - ri.before); at.setHours(9, 0, 0, 0);
      if (at.getTime() < now) { at = new Date(); at.setDate(at.getDate() + 1); at.setHours(9, 0, 0, 0); }
      const bring = F(x, 'Что привезти');
      list.push({ id: hashId('r' + F(x, 'Клиент') + F(x, 'Что')), title: 'Пора написать: ' + F(x, 'Клиент'), body: F(x, 'Что') + ' — ' + fmtD(ri.next) + (bring ? '. Привезти: ' + bring : ''), schedule: { at, allowWhileIdle: true } });
    }
    for (const x of plan) {
      if (/сделан|готов|отмен|пример/i.test(F(x, 'Статус') + Object.values(x).join(' '))) continue;
      const d = parseDate(F(x, 'Дата')); if (!d) continue;
      const tm = F(x, 'Время').match(/(\d{1,2})[:.](\d{2})/), at = new Date(d);
      if (tm) { at.setHours(+tm[1], +tm[2], 0, 0); at.setTime(at.getTime() - 3600e3); } else at.setHours(8, 0, 0, 0);
      if (at.getTime() < now) continue;
      list.push({ id: hashId('p' + F(x, 'Дата') + F(x, 'Время') + F(x, 'Что сделать')), title: (tm ? F(x, 'Время') + ' ' : 'Сегодня: ') + F(x, 'Что сделать'), body: [F(x, 'Кого'), F(x, 'Адрес')].filter(Boolean).join(' · '), schedule: { at, allowWhileIdle: true } });
    }
    if (list.length) await LN.schedule({ notifications: list.slice(0, 60) });
  } catch (e) { console.warn('notifications', e); }
}
async function nativeListen() {
  const SR = PL.SpeechRecognition;
  try {
    const p = await SR.requestPermissions(); if (p.speechRecognition && p.speechRecognition !== 'granted') { toast('Нет доступа к микрофону'); return; }
    const r = await SR.start({ language: 'ru-RU', maxResults: 1, prompt: 'Скажите команду', partialResults: false, popup: true });
    const t = r && r.matches && r.matches[0]; if (t) handleCommand(t); else toast('Не расслышал');
  } catch (e) { toast('Не расслышал: ' + (e.message || e)); }
}
async function nativeSave(name, text) {
  try {
    const r = await PL.Filesystem.writeFile({ path: name, data: text, directory: 'CACHE', encoding: 'utf8' });
    await PL.Share.share({ title: name, url: r.uri, dialogTitle: 'Сохранить копию лиц' });
  } catch (e) { toast('Не удалось сохранить: ' + (e.message || e)); }
}
if (NATIVE) {
  document.addEventListener('click', e => {
    const a = e.target.closest('a[href^="http"]'); if (!a) return;
    e.preventDefault(); location.href = a.href;
  }, true);
  try { PL.App.addListener('appUrlOpen', d => applyConnect(d.url)); PL.App.getLaunchUrl().then(d => d && d.url && applyConnect(d.url)); } catch {}
  try { PL.App.addListener('appStateChange', s => { if (s.isActive) { sync(false); notifyDue(); } }); } catch {}
}

/* ---------- storage (IndexedDB) ---------- */
let dbp;
function db() {
  return dbp ||= new Promise((res, rej) => {
    const r = indexedDB.open('podskazchik', 1);
    r.onupgradeneeded = () => { r.result.createObjectStore('kv'); r.result.createObjectStore('faces', { keyPath: 'id' }); };
    r.onsuccess = () => res(r.result); r.onerror = () => rej(r.error);
  });
}
async function tx(store, mode, fn) {
  const d = await db();
  return new Promise((res, rej) => {
    const t = d.transaction(store, mode), s = t.objectStore(store); let out;
    Promise.resolve(fn(s)).then(v => { out = v; });
    t.oncomplete = () => res(out); t.onerror = () => rej(t.error);
  });
}
const req = r => new Promise((res, rej) => { r.onsuccess = () => res(r.result); r.onerror = () => rej(r.error); });
const kvGet = k => tx('kv', 'readonly', s => req(s.get(k)));
const kvSet = (k, v) => tx('kv', 'readwrite', s => { s.put(v, k); });
const facesAll = () => tx('faces', 'readonly', s => req(s.getAll()));
const facePut = f => tx('faces', 'readwrite', s => { s.put(f); });
const faceDel = id => tx('faces', 'readwrite', s => { s.delete(id); });
const facesClear = () => tx('faces', 'readwrite', s => { s.clear(); });

/* ---------- state ---------- */
let S = { sheets: null, local: [], outbox: [], settings: { url: '', key: '', voice: true, thr: 0.5, photo: true, tpl: '¡Hola {имя}! ¿Cómo está? Ya toca el mantenimiento. ¿Le parece si coordinamos una visita esta semana?' }, synced: null };
let contacts = [], jobs = [], needs = [], plan = [], rems = [], faces = [];

const SH = { c: 'Контакты', j: 'История работ', n: 'Нужно и могут дать', p: 'План', r: 'Напоминания' };
function rowsToObjs(rows) {
  if (!rows || !rows.length) return [];
  const head = rows[0].map(h => String(h ?? '').trim());
  return rows.slice(1).map(r => { const o = {}; head.forEach((h, i) => { if (h) o[h] = String(r[i] ?? '').trim(); }); return o; })
    .filter(o => Object.values(o).some(v => v));
}
const F = (o, ...names) => { for (const n of names) { for (const k in o) if (k.toLowerCase().startsWith(n.toLowerCase()) && o[k]) return o[k]; } return ''; };

function rebuild() {
  const sh = S.sheets || {};
  const cs = rowsToObjs(sh[SH.c]).filter(o => F(o, 'Имя') || F(o, 'Фамилия'));
  contacts = cs.map(o => mkContact(o, false)).concat(S.local.map(o => mkContact(o, true)));
  jobs = rowsToObjs(sh[SH.j]);
  needs = rowsToObjs(sh[SH.n]);
  plan = rowsToObjs(sh[SH.p]);
  rems = rowsToObjs(sh[SH.r]);
}
function mkContact(o, local) {
  const no = F(o, '№');
  const c = { o, local, no, first: F(o, 'Имя'), last: F(o, 'Фамилия'), mid: F(o, 'Отчество') };
  c.id = local ? o._id : (no ? 'n:' + no : 'r:' + norm(c.first + ' ' + c.last));
  c.full = [c.last, c.first, c.mid].filter(Boolean).join(' ');
  c.short = [c.first, c.last].filter(Boolean).join(' ');
  c.keys = new Set([norm(c.first), norm(c.last), norm(c.first + ' ' + c.last), norm(c.last + ' ' + c.first), norm(c.full), norm(c.first + ' ' + c.mid + ' ' + c.last), no && norm(no)].filter(k => k && k.length > 1));
  return c;
}
const byId = id => contacts.find(c => c.id === id);
const refersTo = (text, c) => { const t = norm(text); if (!t) return false; if (c.keys.has(t)) return true; return t.split(/ ?[,;/] ?/).some(p => c.keys.has(p)); };
const planOf = c => plan.filter(x => refersTo(F(x, 'Кого'), c));
const jobsOf = c => jobs.filter(j => refersTo(F(j, 'Клиент'), c));
const needsOf = c => needs.filter(n => refersTo(F(n, 'Кто'), c));
const parseDate = s => { const m = String(s).match(/(\d{1,2})[.\/-](\d{1,2})[.\/-](\d{2,4})/); if (!m) return 0; const y = +m[3] < 100 ? 2000 + +m[3] : +m[3]; return new Date(y, m[2] - 1, m[1]).getTime(); };

async function save() { await kvSet('state', { sheets: S.sheets, local: S.local, outbox: S.outbox, settings: S.settings, synced: S.synced }); }

/* ---------- sync with Google Sheets (Apps Script) ---------- */
async function sync(manual) {
  const { url, key } = S.settings;
  if (!url || !key) { if (manual) toast('Сначала вставьте ссылку и ключ'); return; }
  if (!navigator.onLine) { if (manual) toast('Нет интернета. Работаю с сохранённой копией'); return; }
  st('обновляю…');
  try {
    await flushOutbox();
    const r = await fetch(url + (url.includes('?') ? '&' : '?') + 'key=' + encodeURIComponent(key), { redirect: 'follow' });
    const j = await r.json();
    if (j.error) throw new Error(j.error);
    S.sheets = j.sheets; S.synced = Date.now();
    S.local = S.local.filter(l => S.outbox.some(o => o.localId === l._id));
    await save(); rebuild(); renderPeople(); showSyncInfo(); renderPlan();
    st(contacts.length + ' чел.'); if (manual) toast('Таблица обновлена');
  } catch (e) {
    st('офлайн-копия'); if (manual) toast('Не удалось обновить: ' + e.message, 4000);
  }
}
async function flushOutbox() {
  const { url, key } = S.settings;
  for (const item of [...S.outbox]) {
    if (item.action === 'setPhoto') { if (!String(item.cidRef).startsWith('n:')) continue; item.no = item.cidRef.slice(2); }
    const r = await fetch(url, { method: 'POST', body: JSON.stringify({ action: 'append', ...item, key }) });
    const j = await r.json();
    if (j.error && item.action === 'setPhoto') { S.outbox = S.outbox.filter(o => o !== item); await save(); continue; }
    if (j.error) throw new Error(j.error);
    if (item.localId && j.no) {
      const nid = 'n:' + j.no;
      for (const f of faces.filter(f => f.cid === item.localId)) { f.cid = nid; await facePut(f); }
      S.outbox.forEach(o => { if (o.cidRef === item.localId) o.cidRef = nid; });
    }
    S.outbox = S.outbox.filter(o => o !== item); await save();
  }
}
function showSyncInfo() {
  const ok = S.settings.url && S.settings.key;
  $('#setup').hidden = !!ok;
  $('#conn').textContent = ok ? (S.synced ? 'Подключено. Обновлено ' + new Date(S.synced).toLocaleString('ru-RU', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }) : 'Ссылка есть, нажмите «Подключить»') : 'Не подключено';
  const p = [];
  p.push(S.synced ? 'Обновлено: ' + new Date(S.synced).toLocaleString('ru-RU') : 'Таблица ещё не загружалась');
  p.push('Людей: ' + contacts.length + ', работ: ' + jobs.length);
  if (S.outbox.length) p.push('Ждут отправки в таблицу: ' + S.outbox.length);
  $('#s-info').textContent = p.join('. ');
}
async function importXlsx(file) {
  const wb = XLSX.read(await file.arrayBuffer(), { type: 'array', cellDates: false });
  const sheets = {};
  wb.SheetNames.forEach(n => { sheets[n] = XLSX.utils.sheet_to_json(wb.Sheets[n], { header: 1, raw: false, defval: '' }); });
  S.sheets = sheets; S.synced = Date.now(); await save(); rebuild(); renderPeople(); showSyncInfo();
  st(contacts.length + ' чел.'); toast('Загружено людей: ' + contacts.length);
}

/* ---------- face models ---------- */
let modelsReady;
function loadModels() {
  return modelsReady ||= (async () => {
    st('загружаю модели…');
    try { await faceapi.tf.setBackend('webgl'); } catch { await faceapi.tf.setBackend('cpu'); }
    await faceapi.tf.ready();
    await Promise.all([
      faceapi.nets.ssdMobilenetv1.loadFromUri('models'),
      faceapi.nets.tinyFaceDetector.loadFromUri('models'),
      faceapi.nets.faceLandmark68Net.loadFromUri('models'),
      faceapi.nets.faceRecognitionNet.loadFromUri('models'),
    ]);
    st(contacts.length + ' чел.');
  })();
}
const dist = (a, b) => { let s = 0; for (let i = 0; i < a.length; i++) { const d = a[i] - b[i]; s += d * d; } return Math.sqrt(s); };
function bestMatch(desc) {
  let best = null;
  for (const f of faces) { const d = dist(desc, f.d); if (!best || d < best.d) best = { cid: f.cid, d }; }
  return best && best.d <= S.settings.thr ? best : { cid: null, d: best ? best.d : 9 };
}
async function detectAll(input, fast) {
  await loadModels();
  const opt = fast ? new faceapi.TinyFaceDetectorOptions({ inputSize: 416, scoreThreshold: 0.45 }) : new faceapi.SsdMobilenetv1Options({ minConfidence: 0.45 });
  return faceapi.detectAllFaces(input, opt).withFaceLandmarks().withFaceDescriptors();
}
function crop(src, box, size = 256) {
  const c = document.createElement('canvas'); c.width = c.height = size;
  const pad = box.width * 0.35, x = Math.max(0, box.x - pad), y = Math.max(0, box.y - pad), w = box.width + pad * 2;
  c.getContext('2d').drawImage(src, x, y, w, w, 0, 0, size, size);
  return c.toDataURL('image/jpeg', 0.8);
}
function toCanvas(src, w, h, max = 1280) {
  const k = Math.min(1, max / Math.max(w, h)), c = document.createElement('canvas');
  c.width = Math.round(w * k); c.height = Math.round(h * k);
  c.getContext('2d').drawImage(src, 0, 0, c.width, c.height); return c;
}
async function fileToCanvas(file) {
  const bmp = await createImageBitmap(file, { imageOrientation: 'from-image' }).catch(() => null);
  if (bmp) return toCanvas(bmp, bmp.width, bmp.height);
  const img = new Image(); img.src = URL.createObjectURL(file); await img.decode();
  return toCanvas(img, img.naturalWidth, img.naturalHeight);
}

/* ---------- results ---------- */
let results = []; // {thumb, desc, cid, d}
function addResult(r) {
  if (r.cid) { const ex = results.find(x => x.cid === r.cid); if (ex) { if (r.d < ex.d) Object.assign(ex, r); return; } }
  else if (results.some(x => !x.cid && dist(x.desc, r.desc) < 0.42)) return;
  results.push(r);
}
function renderResults(canvas) {
  const out = $('#out'); let h = '';
  if (canvas) h += '<div class="stage" id="snap"></div>';
  if (!results.length) h += '<div class="card"><b>Лиц не найдено.</b><div class="mut">Попробуйте фото поближе и при хорошем свете, лицом к камере.</div></div>';
  const known = results.filter(r => r.cid && byId(r.cid)), unk = results.filter(r => !r.cid || !byId(r.cid));
  known.forEach(r => { h += hintCard(byId(r.cid), r); });
  if (unk.length) {
    h += '<div class="card"><b>Незнакомые лица</b>';
    unk.forEach((r, i) => { h += `<div class="face"><img src="${r.thumb}" alt=""><div class="t">Пока не знаю, кто это</div><button class="pri" data-teach="${results.indexOf(r)}">Кто это?</button></div>`; });
    h += '</div>';
  }
  out.innerHTML = h;
  if (canvas) $('#snap').append(canvas);
  if (S.settings.voice && known.length) speak((known.length > 1 ? 'Знакомых: ' + known.length + '. ' : '') + known.map(r => voiceText(byId(r.cid))).join(' '));
}
function hintCard(c, r) {
  const o = c.o, js = jobsOf(c).sort((a, b) => parseDate(F(b, 'Дата')) - parseDate(F(a, 'Дата'))), ns = needsOf(c);
  const asks = [F(o, 'О чём спросить'), ...js.map(j => F(j, 'О чём спросить'))].filter(Boolean);
  const sub = [F(o, 'Происхождение'), F(o, 'Профессия')].filter(Boolean).join(' · ');
  const need = [F(o, 'Что нужно ему'), ...ns.filter(n => /нужно/i.test(F(n, 'Тип')) && !/закрыт|готов|сделан/i.test(F(n, 'Статус'))).map(n => F(n, 'Что'))].filter(Boolean);
  const give = [F(o, 'Чем полезен'), ...ns.filter(n => /может/i.test(F(n, 'Тип'))).map(n => F(n, 'Что'))].filter(Boolean);
  const tel = F(o, 'Телефон'), telD = tel.replace(/[^\d]/g, '');
  const unsure = r && r.d > S.settings.thr - 0.08;
  const avoid = F(o, 'Каких тем избегать'), talk = F(o, 'О чём можно говорить');
  const img = r ? r.thumb : (faces.find(f => f.cid === c.id) || {}).thumb;
  let h = `<div class="card hint"><div class="face" style="padding-top:0">${img ? `<img src="${img}" alt="">` : ''}<div class="t">
    <p class="who">${esc(c.first || c.last)}</p><p class="full">${esc(c.full)}</p>${sub ? `<div class="mut">${esc(sub)}</div>` : ''}${unsure ? '<div class="chip o">похоже, проверьте</div>' : ''}</div></div>`;
  if (avoid) h += `<div class="ask" style="background:light-dark(#fde8e6,#3d1c19)">Осторожно: ${esc(avoid)}</div>`;
  if (asks.length) h += `<div class="ask">Спросите: ${esc(asks[0])}</div>`;
  h += '<dl>';
  if (js.length) h += `<dt>Что вы делали</dt>${js.slice(0, 2).map(j => `<dd>${esc(F(j, 'Что делали'))} <span class="mut">${esc(F(j, 'Дата'))}</span></dd>`).join('')}`;
  if (need.length) h += `<dt>Ему нужно</dt><dd>${esc(need[0])}</dd>`;
  if (talk) h += `<dt>Можно поговорить</dt><dd>${esc(talk.replace(/^По новостям:\s*/, ''))}</dd>`;
  h += '</dl><details><summary>Подробнее</summary><dl>';
  const rs = remsOf(c), pl = planOf(c).filter(x => !/сделан|готов|отмен/i.test(F(x, 'Статус')));
  if (js.length > 2) h += `<dt>Ещё работы</dt>${js.slice(2, 6).map(j => `<dd>${esc(F(j, 'Дата'))} · ${esc(F(j, 'Что делали'))}</dd>`).join('')}`;
  if (rs.length) h += `<dt>Напоминания</dt>${rs.map(x => { const ri = remInfo(x); return `<dd>${esc(F(x, 'Что'))}: ${ri.next ? esc(fmtD(ri.next)) : ''}${F(x, 'Что привезти') ? ' · привезти: ' + esc(F(x, 'Что привезти')) : ''}</dd>`; }).join('')}`;
  if (pl.length) h += `<dt>В плане</dt>${pl.slice(0, 3).map(x => `<dd>${esc(F(x, 'Дата'))} ${esc(F(x, 'Время'))} · ${esc(F(x, 'Что сделать'))}</dd>`).join('')}`;
  if (need.length > 1) h += `<dt>Ещё нужно</dt>${need.slice(1).map(x => `<dd>${esc(x)}</dd>`).join('')}`;
  if (give.length) h += `<dt>Чем может помочь</dt>${give.map(x => `<dd>${esc(x)}</dd>`).join('')}`;
  if (asks.length > 1) h += `<dt>Ещё можно спросить</dt>${asks.slice(1, 4).map(x => `<dd>${esc(x)}</dd>`).join('')}`;
  [['Адрес', 'Адрес'], ['Город', 'Район'], ['Отношения', 'Отношения'], ['Следующий шаг', 'Следующий шаг'], ['Как узнать', 'Приметы'], ['Кого знает', 'Его связи'], ['Как познакомились', 'Как познакомились'], ['Заметки', 'Заметки'], ['Справка из интернета', 'Из интернета']]
    .forEach(([k, t]) => { const v = F(o, k); if (v) h += `<dt>${t}</dt><dd style="white-space:pre-line">${esc(v)}</dd>`; });
  if (tel) h += `<dt>Телефон</dt><dd>${esc(tel)}</dd>`;
  h += `</dl><div class="two"><button data-rem="${esc(c.id)}">+ Напоминание</button>${c.no && !c.local ? `<button data-web="${esc(c.no)}">Найти в интернете</button>` : ''}<button data-say="${esc(c.id)}">Сказать вслух</button></div></details>`;
  h += `<div class="two">${telD.length > 6 ? `<a class="btn" href="https://wa.me/${esc(telD)}">WhatsApp</a>` : ''}<button data-job="${esc(c.id)}">+ Заметка</button><button data-plan="${esc(c.id)}">+ В план</button></div>`;
  if (r) h += `<div class="c"><button class="lnk" data-wrong="${results.indexOf(r)}">Это не ${esc(c.first || 'он')}</button></div>`;
  return h + '</div>';
}
function voiceText(c) {
  const o = c.o, js = jobsOf(c).sort((a, b) => parseDate(F(b, 'Дата')) - parseDate(F(a, 'Дата')));
  const ask = F(o, 'О чём спросить') || (js[0] && F(js[0], 'О чём спросить'));
  let t = `${c.short}.`;
  if (F(o, 'Происхождение')) t += ' ' + F(o, 'Происхождение') + '.';
  if (js[0]) t += ' Вы делали: ' + F(js[0], 'Что делали') + '.';
  if (ask) t += ' Спросите: ' + ask + '.';
  if (F(o, 'Каких тем избегать')) t += ' Осторожно: ' + F(o, 'Каких тем избегать');
  return t;
}
function speak(t) {
  if (NATIVE && PL.TextToSpeech) { PL.TextToSpeech.stop().catch(() => {}).then(() => PL.TextToSpeech.speak({ text: t, lang: 'ru-RU', rate: 1.0, category: 'playback' })).catch(() => {}); return; }
  try { speechSynthesis.cancel(); const u = new SpeechSynthesisUtterance(t); u.lang = 'ru-RU'; u.rate = 1.05; speechSynthesis.speak(u); } catch {}
}

/* ---------- processing inputs ---------- */
const prog = p => { const b = $('#prog'); b.hidden = p == null; if (p != null) b.firstElementChild.style.width = Math.round(p * 100) + '%'; };
async function processCanvas(canvas, keep) {
  const det = await detectAll(canvas);
  const ctx = canvas.getContext('2d'), fs = Math.round(Math.max(18, canvas.width / 30)); ctx.lineWidth = Math.max(3, canvas.width / 250); ctx.font = `600 ${fs}px system-ui`;
  for (const d of det) {
    const m = bestMatch(d.descriptor), b = d.detection.box, c = m.cid && byId(m.cid);
    addResult({ thumb: crop(canvas, b), desc: Array.from(d.descriptor), cid: c ? m.cid : null, d: m.d });
  }
  for (const d of det) {
    const m = bestMatch(d.descriptor), b = d.detection.box, c = m.cid && byId(m.cid);
    ctx.strokeStyle = c ? '#1f9d6b' : '#ff7a2f'; ctx.strokeRect(b.x, b.y, b.width, b.height);
    const label = c ? (c.first || c.last) : '?'; ctx.fillStyle = ctx.strokeStyle;
    const tw = ctx.measureText(label).width + 12, fh = fs + 8;
    ctx.fillRect(b.x, Math.max(0, b.y - fh), tw, fh); ctx.fillStyle = '#fff'; ctx.fillText(label, b.x + 6, Math.max(fh - 8, b.y - 8));
  }
  return keep ? canvas : null;
}
async function handleImages(files) {
  stopLive(); results = []; $('#tip').hidden = true; prog(0); let last = null;
  try {
    for (let i = 0; i < files.length; i++) { const c = await fileToCanvas(files[i]); last = await processCanvas(c, true); prog((i + 1) / files.length); }
    renderResults(files.length === 1 ? last : null);
  } catch (e) { toast('Ошибка: ' + e.message, 4000); }
  prog(null);
}
async function handleVideo(file) {
  stopLive(); results = []; $('#tip').hidden = true; prog(0); st('смотрю видео…');
  const v = document.createElement('video'); v.muted = true; v.playsInline = true; v.preload = 'auto'; v.src = URL.createObjectURL(file);
  try {
    await new Promise((res, rej) => { v.onloadeddata = res; v.onerror = () => rej(new Error('видео не открывается')); });
    const dur = v.duration || 1, n = Math.min(90, Math.max(3, Math.ceil(dur * 2))), step = dur / n;
    for (let i = 0; i < n; i++) {
      v.currentTime = Math.min(dur - 0.05, i * step + step / 2);
      await new Promise(r => { v.onseeked = r; });
      await processCanvas(toCanvas(v, v.videoWidth, v.videoHeight, 1280), false); prog((i + 1) / n);
    }
    renderResults(null);
  } catch (e) { toast('Ошибка: ' + e.message, 4000); }
  URL.revokeObjectURL(v.src); prog(null); st(contacts.length + ' чел.');
}

/* ---------- live camera ---------- */
let stream = null, facing = 'environment', loopT = null, lastSaid = {}, streak = {};
async function startLive() {
  results = []; $('#out').innerHTML = ''; $('#tip').hidden = true;
  $('#live').hidden = false; $('#live-msg').hidden = false; $('#live-msg').textContent = 'Включаю камеру… Если появится вопрос о камере, нажмите «Разрешить».';
  const v = $('#vid');
  try {
    stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: facing, width: { ideal: 1280 } }, audio: false });
  } catch (e) {
    $('#live').hidden = true;
    const msg = /NotAllowed|Permission/i.test(e.name + e.message) ? 'Камера запрещена. Разрешите её: значок камеры в адресной строке (на телефоне: Настройки → Приложения → Клиенты → Разрешения → Камера).'
      : /NotFound|Overconstrained/i.test(e.name) ? 'Камера не найдена. Нажмите «Фото» или «Из галереи».' : 'Камера не включилась: ' + e.message;
    $('#out').innerHTML = `<div class="card warn"><b>${esc(msg)}</b></div>`; return;
  }
  v.srcObject = stream; await v.play().catch(() => {});
  $('#live-msg').textContent = 'Готовлю узнавание лиц…';
  try { await loadModels(); } catch (e) { $('#live-msg').textContent = 'Не удалось загрузить узнавание: ' + e.message; return; }
  $('#live-msg').hidden = true; tick();
}
function stopLive() {
  clearTimeout(loopT); loopT = null;
  if (stream) stream.getTracks().forEach(t => t.stop()); stream = null; $('#live').hidden = true;
}
async function tick() {
  if (!stream) return;
  const v = $('#vid'), ov = $('#ov');
  try {
    const det = await detectAll(v, true);
    ov.width = v.videoWidth; ov.height = v.videoHeight; const ctx = ov.getContext('2d'); ctx.clearRect(0, 0, ov.width, ov.height);
    ctx.lineWidth = 4; ctx.font = '600 28px system-ui';
    const seen = new Set();
    for (const d of det) {
      const m = bestMatch(d.descriptor), b = d.detection.box, c = m.cid && byId(m.cid);
      ctx.strokeStyle = c ? '#1f9d6b' : '#ff7a2f'; ctx.strokeRect(b.x, b.y, b.width, b.height);
      const label = c ? (c.first || c.last) : '?'; ctx.fillStyle = ctx.strokeStyle; ctx.fillRect(b.x, b.y - 36, ctx.measureText(label).width + 14, 36); ctx.fillStyle = '#fff'; ctx.fillText(label, b.x + 7, b.y - 9);
      if (c) {
        seen.add(c.id); streak[c.id] = (streak[c.id] || 0) + 1;
        if (streak[c.id] >= 2 && !results.some(r => r.cid === c.id)) {
          results.push({ thumb: crop(v, b), desc: Array.from(d.descriptor), cid: c.id, d: m.d });
          $('#out').innerHTML = `<p class="mut">Узнано: ${results.length}</p>` + results.slice().reverse().map(r => hintCard(byId(r.cid), r)).join('');
        }
        if (streak[c.id] >= 2 && S.settings.voice && Date.now() - (lastSaid[c.id] || 0) > 120000) { lastSaid[c.id] = Date.now(); speak(voiceText(c)); }
      }
    }
    for (const k in streak) if (!seen.has(k)) streak[k] = 0;
  } catch (e) { console.warn(e); }
  loopT = setTimeout(tick, 350);
}
async function grabFrame() {
  const v = $('#vid'); if (!stream) return;
  const c = toCanvas(v, v.videoWidth, v.videoHeight); stopLive(); results = [];
  await processCanvas(c, true); renderResults(c);
}

/* ---------- teaching ---------- */
function openDlg(html) { $('#dlg-in').innerHTML = html; const d = $('#dlg'); if (!d.open) d.showModal(); return d; }
function closeDlg() { $('#dlg').close(); }
function pickPerson(title, thumb, onPick) {
  const draw = q => {
    const nq = norm(q), list = contacts.filter(c => !nq || norm(c.full + ' ' + F(c.o, 'Профессия') + ' ' + F(c.o, 'Город') + ' ' + F(c.o, 'Как узнать')).includes(nq)).slice(0, 60);
    $('#pk-l').innerHTML = list.map(c => `<div class="face" data-pick="${esc(c.id)}">${avatar(c)}<div class="t"><b>${esc(c.short || c.full)}</b><div class="mut">${esc([F(c.o, 'Профессия'), F(c.o, 'Город')].filter(Boolean).join(' · '))}</div></div></div>`).join('') || '<p class="mut">Никого не нашёл. Добавьте нового человека.</p>';
  };
  openDlg(`${thumb ? `<img src="${thumb}" style="width:96px;height:96px;border-radius:14px;float:right;margin-left:10px" alt="">` : ''}<h2 style="margin-top:0">${esc(title)}</h2>
    <input type="search" id="pk-q" placeholder="Начните вводить имя…"><div class="row"><button class="pri" id="pk-new">+ Новый человек</button><button id="pk-x">Отмена</button></div><div class="list" id="pk-l" style="clear:both"></div>`);
  draw(''); $('#pk-q').oninput = e => draw(e.target.value);
  $('#pk-x').onclick = closeDlg;
  $('#pk-l').onclick = e => { const el = e.target.closest('[data-pick]'); if (el) { closeDlg(); onPick(el.dataset.pick); } };
  $('#pk-new').onclick = () => newPersonForm($('#pk-q').value, thumb, onPick);
}
const NEWF = [['Имя', 'Имя'], ['Фамилия', 'Фамилия'], ['Отчество', 'Отчество (если есть)'], ['Происхождение', 'Происхождение (итальянец, местный…)'], ['Профессия / чем занимается', 'Профессия / чем занимается'], ['Город / район', 'Город / район'], ['Телефон / WhatsApp', 'Телефон / WhatsApp'], ['Как узнать (внешность, приметы)', 'Приметы'], ['Что нужно ему', 'Что ему нужно'], ['О чём спросить при встрече', 'О чём спросить при встрече']];
function newPersonForm(prefill, thumb, onDone) {
  const [a, b] = String(prefill || '').trim().split(/\s+/);
  openDlg(`<h2 style="margin-top:0">Новый человек</h2>${NEWF.map(([k, l], i) => `<label for="nf${i}">${esc(l)}</label><input type="text" id="nf${i}" value="${esc(i === 0 ? a || '' : i === 1 ? b || '' : '')}">`).join('')}
    <div class="sw"><input type="checkbox" id="nf-cl"><label for="nf-cl" style="margin:0;color:inherit">Мой клиент по кондиционерам</label></div>
    <p class="mut">Сохранится в телефоне и уйдёт в Google Таблицу, как только будет интернет.</p>
    <div class="row"><button class="pri" id="nf-ok">Сохранить</button><button id="nf-x">Отмена</button></div>`);
  $('#nf-x').onclick = closeDlg;
  $('#nf-ok').onclick = async () => {
    const row = {}; NEWF.forEach(([k], i) => { const v = $('#nf' + i).value.trim(); if (v) row[k] = v; });
    if (!row['Имя'] && !row['Фамилия']) { toast('Нужно хотя бы имя'); return; }
    row['Мой клиент по кондиционерам?'] = $('#nf-cl').checked ? 'Да' : 'Нет';
    row['Дата знакомства'] = new Date().toLocaleDateString('ru-RU');
    const id = 'l:' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
    S.local.push({ ...row, _id: id }); S.outbox.push({ sheet: SH.c, row, localId: id });
    await save(); rebuild(); renderPeople(); closeDlg(); onDone && onDone(id); sync(false);
  };
}
async function teach(idx) {
  const r = results[idx];
  pickPerson('Кто это?', r.thumb, async cid => {
    const first = !faces.some(f => f.cid === cid);
    await facePut({ id: 'f' + Date.now() + Math.random().toString(36).slice(2, 6), cid, d: r.desc, thumb: r.thumb, at: Date.now() });
    faces = await facesAll(); r.cid = cid; r.d = 0;
    if (first && S.settings.photo) queuePhoto(cid, r.thumb);
    toast('Запомнил: ' + (byId(cid)?.short || '')); renderResults(null); renderPeople();
  });
}
async function wrong(idx) {
  const r = results[idx];
  pickPerson('Кто это на самом деле?', r.thumb, async cid => {
    await facePut({ id: 'f' + Date.now(), cid, d: r.desc, thumb: r.thumb, at: Date.now() });
    faces = await facesAll(); r.cid = cid; r.d = 0; toast('Исправил'); renderResults(null);
  });
}
function jobForm(cid) {
  const c = byId(cid); if (!c) return;
  openDlg(`<h2 style="margin-top:0">${esc(c.short)}: работа или заметка</h2>
    <label for="jf1">Что делали</label><input type="text" id="jf1" placeholder="Чистка кондиционера в спальне">
    <label for="jf2">Адрес / объект</label><input type="text" id="jf2">
    <label for="jf3">О чём спросить в следующий раз</label><input type="text" id="jf3" placeholder="Как кондиционер, не капает?">
    <label for="jf4">Следующее обслуживание</label><input type="text" id="jf4" placeholder="01.06.2027">
    <div class="row"><button class="pri" id="jf-ok">Сохранить</button><button id="jf-x">Отмена</button></div>`);
  $('#jf-x').onclick = closeDlg;
  $('#jf-ok').onclick = async () => {
    const row = { 'Дата': new Date().toLocaleDateString('ru-RU'), 'Клиент': c.short, 'Что делали': $('#jf1').value.trim(), 'Адрес / объект': $('#jf2').value.trim(), 'О чём спросить при встрече': $('#jf3').value.trim(), 'Следующее обслуживание': $('#jf4').value.trim() };
    if (!row['Что делали'] && !row['О чём спросить при встрече']) { toast('Заполните хотя бы одно поле'); return; }
    S.sheets = S.sheets || {}; const sh = S.sheets[SH.j] ||= [['Дата', 'Клиент', 'Что делали', 'Адрес / объект', 'Сумма', 'Следующее обслуживание', 'О чём спросить при встрече', 'Заметки']];
    sh.push(sh[0].map(h => row[h] || ''));
    S.outbox.push({ sheet: SH.j, row }); await save(); rebuild(); closeDlg(); toast('Сохранено'); sync(false);
    if (results.length) renderResults(null);
  };
}

/* ---------- people ---------- */
function avatar(c) { const f = faces.find(f => f.cid === c.id); return f ? `<img src="${f.thumb}" alt="">` : `<div class="av" style="display:grid;place-items:center;font-weight:700;font-size:22px">${esc((c.first || c.last || '?')[0])}</div>`; }
function renderPeople() {
  const q = norm($('#q').value);
  const list = contacts.filter(c => !q || norm(c.full + ' ' + Object.values(c.o).join(' ')).includes(q));
  $('#ppl').innerHTML = list.map(c => { const n = faces.filter(f => f.cid === c.id).length;
    return `<div class="face" data-open="${esc(c.id)}">${avatar(c)}<div class="t"><b>${esc(c.short || c.full)}</b>${c.local ? ' <span class="chip o">не в таблице</span>' : ''}<div class="mut">${esc([F(c.o, 'Происхождение'), F(c.o, 'Профессия'), F(c.o, 'Город')].filter(Boolean).join(' · '))}</div><div class="mut">${n ? 'лицо: ' + n + ' фото' : 'лицо не добавлено'}</div></div></div>`; }).join('')
    || '<p class="mut">Пока пусто. Подключите Google Таблицу или загрузите Excel в Настройках.</p>';
  $('#s-faces').textContent = 'Запомнено фото лиц: ' + faces.length + ', людей: ' + new Set(faces.map(f => f.cid)).size;
}
function openPerson(cid) {
  const c = byId(cid); if (!c) return; const fs = faces.filter(f => f.cid === cid);
  openDlg(hintCard(c, null) + `<div class="card"><b>Фото лица (${fs.length})</b><div class="chips">${fs.map(f => `<span style="position:relative"><img src="${f.thumb}" style="width:64px;height:64px;border-radius:10px" alt=""><button data-cphoto="${f.id}" aria-label="Поставить в Google Контакт" style="position:absolute;bottom:-6px;right:-6px;min-height:28px;padding:0 6px;border-radius:99px;font-size:12px">☎</button><button data-delf="${f.id}" aria-label="Удалить фото" style="position:absolute;top:-6px;right:-6px;min-height:28px;padding:0 8px;border-radius:99px">×</button></span>`).join('')}</div>
    <p class="mut">Добавьте 2–3 фото с разных сторон, так узнаёт надёжнее. Кнопка ☎ ставит это фото в Google Контакт, чтобы видеть его при звонке.</p><div class="row"><button class="pri" id="pf-add">Добавить фото лица</button><button id="pf-x">Закрыть</button></div>
    <input type="file" id="pf-f" accept="image/*" multiple hidden></div>`);
  $('#pf-x').onclick = closeDlg;
  $('#pf-add').onclick = () => $('#pf-f').click();
  $('#pf-f').onchange = async e => {
    let added = 0, many = 0;
    for (const file of e.target.files) {
      const cv = await fileToCanvas(file), det = await detectAll(cv);
      if (!det.length) continue; if (det.length > 1) many++;
      const d = det.sort((a, b) => b.detection.box.area - a.detection.box.area)[0];
      await facePut({ id: 'f' + Date.now() + Math.random().toString(36).slice(2, 6), cid, d: Array.from(d.descriptor), thumb: crop(cv, d.detection.box), at: Date.now() }); added++;
    }
    faces = await facesAll(); renderPeople(); openPerson(cid);
    toast(added ? `Добавлено фото: ${added}` + (many ? '. На некоторых несколько лиц, взял самое крупное' : '') : 'Лицо на фото не найдено');
  };
}

/* ---------- plan, voice commands, web research ---------- */
const MONTHS = ['январ', 'феврал', 'март', 'апрел', 'ма', 'июн', 'июл', 'август', 'сентябр', 'октябр', 'ноябр', 'декабр'];
const WD = [['воскресен', 0], ['понедельн', 1], ['вторник', 2], ['сред', 3], ['четверг', 4], ['пятниц', 5], ['суббот', 6]];
const fmtD = d => String(d.getDate()).padStart(2, '0') + '.' + String(d.getMonth() + 1).padStart(2, '0') + '.' + d.getFullYear();
function parseCommand(text) {
  let t = ' ' + text.toLowerCase().replace(/ё/g, 'е') + ' ', date = null, time = '';
  const today = new Date(); today.setHours(0, 0, 0, 0);
  const cut = re => { const m = t.match(re); if (m) t = t.replace(m[0], ' '); return m; };
  let m;
  if (cut(/\s(сегодня)\s/)) date = new Date(today);
  else if (cut(/\s(послезавтра)\s/)) { date = new Date(today); date.setDate(date.getDate() + 2); }
  else if (cut(/\s(завтра)\s/)) { date = new Date(today); date.setDate(date.getDate() + 1); }
  if (!date && (m = cut(/\s(\d{1,2})[.\/](\d{1,2})(?:[.\/](\d{2,4}))?\s/))) { date = new Date(m[3] ? (+m[3] < 100 ? 2000 + +m[3] : +m[3]) : today.getFullYear(), m[2] - 1, +m[1]); if (date < today) date.setFullYear(date.getFullYear() + 1); }
  if (!date && (m = cut(/\s(\d{1,2})(?:-?го)?\s+(январ|феврал|март|апрел|ма[йя]|июн|июл|август|сентябр|октябр|ноябр|декабр)[а-я]*\s/))) {
    const mi = MONTHS.findIndex(x => m[2].startsWith(x)); date = new Date(today.getFullYear(), mi, +m[1]); if (date < today) date.setFullYear(date.getFullYear() + 1);
  }
  if (!date) for (const [w, n] of WD) { if ((m = cut(new RegExp('\\s(?:в|во|на)?\\s*(' + w + '[а-я]*)\\s')))) { date = new Date(today); date.setDate(date.getDate() + ((n - date.getDay() + 7) % 7 || 7)); break; } }
  if ((m = cut(/\s(?:в|к)\s+(\d{1,2})(?:[:.](\d{2}))?\s*(?:час[а-я]*)?\s*(утра|дня|вечера)?\s/))) {
    let h = +m[1]; if ((m[3] === 'дня' || m[3] === 'вечера') && h < 12) h += 12; time = String(h).padStart(2, '0') + ':' + (m[2] || '00');
  }
  // person: longest contact name found in text (with Russian endings: Карлосу, Ане, Бенитеса)
  const stemRe = k => k.split(' ').map(w => (w.length > 2 && /[аяоеыйь]$/.test(w) ? w.slice(0, -1) : w).replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '[а-яa-z]{0,3}').join('\\s+');
  let who = null, wk = '';
  const nt = ' ' + norm(t) + ' ';
  for (const c of contacts) for (const k of c.keys) {
    if (k.length > wk.length && k.length > 2 && !/^\d/.test(k) && new RegExp('\\s' + stemRe(k) + '\\s').test(nt)) { who = c; wk = k; }
  }
  if (who) { t = ' ' + norm(t) + ' '; t = t.replace(new RegExp('\\s(?:к|у|для|с|от)?\\s*' + stemRe(wk) + '\\s'), ' '); }
  let what = t.replace(/\s(напомни|запланируй|запиши|план|надо|нужно|мне|пожалуйста|в план)\s/g, ' ').replace(/\s+/g, ' ').trim();
  what = what.replace(/^(и|к|у|в)\s/, '');
  return { date: date ? fmtD(date) : '', time, cid: who ? who.id : '', what: what ? what[0].toUpperCase() + what.slice(1) : '' };
}
function planForm(p) {
  const c = p.cid ? byId(p.cid) : null;
  openDlg(`<h2 style="margin-top:0">Добавить в план</h2>
    ${p.heard ? `<p class="mut">Услышал: «${esc(p.heard)}»</p>` : ''}
    <label for="pl1">Дата</label><input type="text" id="pl1" value="${esc(p.date || '')}" placeholder="дд.мм.гггг">
    <label for="pl2">Время</label><input type="text" id="pl2" value="${esc(p.time || '')}" placeholder="10:00">
    <label for="pl3">Кого / клиент</label><input type="text" id="pl3" list="pl-names" value="${esc(c ? c.short : '')}">
    <datalist id="pl-names">${contacts.map(x => `<option value="${esc(x.short)}">`).join('')}</datalist>
    <label for="pl4">Адрес</label><input type="text" id="pl4" value="${esc(c ? F(c.o, 'Адрес') : '')}">
    <label for="pl5">Что сделать</label><input type="text" id="pl5" value="${esc(p.what || '')}">
    <p class="mut">Запишется в лист «План» Google Таблицы и в Google Календарь, как только будет интернет.</p>
    <div class="row"><button class="pri" id="pl-ok">Сохранить</button><button id="pl-x">Отмена</button></div>`);
  $('#pl-x').onclick = closeDlg;
  $('#pl3').onchange = () => { const x = contacts.find(x => x.short === $('#pl3').value); if (x && !$('#pl4').value) $('#pl4').value = F(x.o, 'Адрес'); };
  $('#pl-ok').onclick = async () => {
    const row = { 'Дата': $('#pl1').value.trim(), 'Время': $('#pl2').value.trim(), 'Кого / клиент': $('#pl3').value.trim(), 'Адрес': $('#pl4').value.trim(), 'Что сделать': $('#pl5').value.trim(), 'Статус': 'Запланировано', 'Добавлено': new Date().toLocaleString('ru-RU') };
    if (!row['Что сделать']) { toast('Напишите, что сделать'); return; }
    S.sheets = S.sheets || {}; const sh = S.sheets[SH.p] ||= [['Дата', 'Время', 'Кого / клиент', 'Адрес', 'Что сделать', 'Статус', 'Заметки', 'Добавлено']];
    sh.push(sh[0].map(h => row[h] || ''));
    S.outbox.push({ sheet: SH.p, row }); await save(); rebuild(); renderPlan(); closeDlg(); toast('Добавлено в план'); sync(false);
  };
}
function renderPlan() {
  renderRems(); renderToday(); clearTimeout(renderPlan.t); renderPlan.t = setTimeout(scheduleNative, 1500);
  const el = $('#plan'); if (!el) return;
  const today = new Date(); today.setHours(0, 0, 0, 0);
  const items = plan.map((x, i) => ({ x, i, t: parseDate(F(x, 'Дата')) })).filter(o => !/пример/i.test(Object.values(o.x).join(' ')) || plan.length < 3);
  const open = items.filter(o => !/сделан|готов|отмен/i.test(F(o.x, 'Статус'))).sort((a, b) => (a.t || 9e15) - (b.t || 9e15) || F(a.x, 'Время').localeCompare(F(b.x, 'Время')));
  el.innerHTML = open.map(({ x, i, t }) => `<div class="face"><div class="av" style="display:grid;place-items:center;text-align:center;font-size:13px;line-height:1.2;${t && t < today.getTime() ? 'background:var(--warn);color:#fff' : ''}">${esc(F(x, 'Дата') || 'без даты')}<br>${esc(F(x, 'Время'))}</div><div class="t"><b>${esc(F(x, 'Что сделать'))}</b><div class="mut">${esc([F(x, 'Кого'), F(x, 'Адрес')].filter(Boolean).join(' · '))}</div></div><button data-done="${i}" aria-label="Сделано">✓</button></div>`).join('')
    || '<p class="mut">План пуст. Нажмите «Сказать команду» и скажите, например: «Завтра в 10 съездить к Карлосу почистить кондиционер».</p>';
}
async function planDone(i) {
  const x = plan[i]; if (!x) return;
  const sh = S.sheets[SH.p], head = sh[0], ci = head.indexOf('Статус');
  const r = sh.find((row, k) => k > 0 && head.every((h, j) => String(row[j] ?? '') === String(x[h] ?? '')));
  if (r && ci >= 0) r[ci] = 'Сделано';
  S.outbox.push({ action: 'setCell', sheet: SH.p, match: { 'Дата': F(x, 'Дата'), 'Кого / клиент': F(x, 'Кого'), 'Что сделать': F(x, 'Что сделать') }, set: { 'Статус': 'Сделано' } });
  await save(); rebuild(); renderPlan(); toast('Отмечено: сделано'); sync(false);
}
let recog = null;
function listen() {
  if (NATIVE && PL.SpeechRecognition) return nativeListen();
  const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (!SR) { toast('Распознавание речи недоступно в этом браузере. Откройте в Chrome.'); return; }
  if (recog) { recog.stop(); return; }
  recog = new SR(); recog.lang = 'ru-RU'; recog.interimResults = false; recog.maxAlternatives = 1;
  const b = $('#b-mic span'), b2 = $('#b-mic2 span'); b.textContent = b2.textContent = 'Слушаю…';
  recog.onresult = e => handleCommand(e.results[0][0].transcript);
  recog.onerror = e => toast('Не расслышал: ' + e.error);
  recog.onend = () => { recog = null; b.textContent = b2.textContent = 'Сказать'; };
  recog.start();
}
function handleCommand(text) {
  const t = text.toLowerCase();
  if (/^(кто это|узнай|камера)/.test(t)) { show('rec'); startLive(); return; }
  const fm = t.match(/^(найди|покажи|открой)\s+(.+)/);
  if (fm) { const c = contacts.find(c => [...c.keys].some(k => norm(fm[2]).includes(k))); if (c) { openPerson(c.id); return; } }
  const p = parseCommand(text); p.heard = text;
  const ev = t.match(/(?:кажд[а-я]*|раз в)\s+(\d+\s*)?(полгода|дн[а-я]*|день|недел[а-я]*|месяц[а-я]*|мес|год[а-я]*|лет)/);
  if (ev || /полгода/.test(t)) {
    const u = ev ? ev[2] : 'полгода', n = ev && ev[1] ? ev[1].trim() + ' ' : '';
    p.every = /полгод/.test(u) ? '6 мес' : n + (/^дн|^день/.test(u) ? 'дней' : /^нед/.test(u) ? 'нед' : /^мес/.test(u) ? 'мес' : 'год');
    if (!n && !/полгод/.test(u)) p.every = '1 ' + p.every.replace('дней', 'день');
    p.what = p.what.replace(/(напомина[а-я]*|напомни|кажд[а-я]*|раз в|полгода|\d+|дн[а-я]*|недел[а-я]*|месяц[а-я]*|год[а-я]*)\s*/gi, '').trim();
    p.what = p.what ? p.what[0].toUpperCase() + p.what.slice(1) : '';
    remForm(p); return;
  }
  planForm(p);
}
async function research(no) {
  const { url, key } = S.settings;
  if (!url || !navigator.onLine) { toast('Нужен интернет и подключённая таблица'); return; }
  toast('Ищу в открытых новостях…', 4000);
  try {
    const j = await (await fetch(url, { method: 'POST', body: JSON.stringify({ key, action: 'research', no }) })).json();
    if (j.error) throw new Error(j.error);
    await sync(false); closeDlg(); const c = contacts.find(c => c.no === String(no)); if (c) openPerson(c.id);
    toast(j.found ? 'Справка обновлена' : 'В новостях ничего не найдено');
  } catch (e) { toast('Ошибка: ' + e.message, 4000); }
}

function queuePhoto(cid, thumb) {
  S.outbox = S.outbox.filter(o => !(o.action === 'setPhoto' && o.cidRef === cid));
  S.outbox.push({ action: 'setPhoto', cidRef: cid, photo: thumb }); save().then(() => sync(false));
}
/* ---------- reminders: service & consumables ---------- */
function addInterval(d, txt) {
  const t = String(txt).toLowerCase(), r = new Date(d.getTime());
  if (/полгод/.test(t)) { r.setMonth(r.getMonth() + 6); return r; }
  const m = t.match(/(\d+)?\s*(дн|день|дня|сут|нед|мес|год|лет)/); if (!m) return null;
  const n = m[1] ? +m[1] : 1;
  if (/^(дн|день|дня|сут)/.test(m[2])) r.setDate(r.getDate() + n);
  else if (m[2] === 'нед') r.setDate(r.getDate() + 7 * n);
  else if (m[2] === 'мес') r.setMonth(r.getMonth() + n);
  else r.setFullYear(r.getFullYear() + n);
  return r;
}
function remInfo(x) {
  const last = parseDate(F(x, 'Последний раз'));
  const next = last ? addInterval(new Date(last), F(x, 'Как часто')) : (parseDate(F(x, 'Следующий раз')) ? new Date(parseDate(F(x, 'Следующий раз'))) : null);
  const today = new Date(); today.setHours(0, 0, 0, 0);
  const left = next ? Math.round((next - today) / 864e5) : null, before = parseInt(F(x, 'Напомнить за'), 10) || 7;
  return { next, left, before, due: left != null && left <= before, off: /пауза|закрыт|отмен/i.test(F(x, 'Статус')) };
}
const remsOf = c => rems.filter(x => refersTo(F(x, 'Клиент'), c) && !remInfo(x).off);
const leftTxt = l => l < 0 ? `просрочено ${-l} дн.` : l === 0 ? 'сегодня' : `через ${l} дн.`;
function remRow(x, i) {
  const ri = remInfo(x), c = contacts.find(c => refersTo(F(x, 'Клиент'), c)), bring = F(x, 'Что привезти');
  const tel = c ? F(c.o, 'Телефон').replace(/[^\d]/g, '') : '';
  const msg = (S.settings.tpl || '').replace(/\{имя\}/g, c ? c.first.replace(/\s*\(.*?\)/, '') : F(x, 'Клиент')).replace(/\{что\}/g, F(x, 'Что'));
  return `<div class="face"><div class="av" style="display:grid;place-items:center;text-align:center;font-size:13px;line-height:1.2;${ri.left != null && ri.left < 0 ? 'background:var(--warn);color:#fff' : ri.due ? 'background:var(--acc);color:#fff' : ''}">${ri.next ? esc(fmtD(ri.next).slice(0, 5)) + '<br>' + esc(leftTxt(ri.left)) : '?'}</div>
    <div class="t"><b>${esc(F(x, 'Клиент'))}: ${esc(F(x, 'Что'))}</b><div class="mut">${esc(F(x, 'Как часто'))}${F(x, 'Последний раз') ? ' · последний раз ' + esc(F(x, 'Последний раз')) : ''}</div>
    ${bring ? `<div>Привезти / заказать: <b>${esc(bring)}</b></div>` : ''}${F(x, 'Остаток') ? `<div class="mut">${esc(F(x, 'Остаток'))}</div>` : ''}
    <div class="row" style="margin-top:6px">${tel.length > 6 ? `<a class="btn" href="https://wa.me/${esc(tel)}?text=${encodeURIComponent(msg)}" target="_blank" rel="noopener">Написать</a>` : ''}<button data-rplan="${i}">В план</button><button data-rdone="${i}">Сделано</button></div></div></div>`;
}
function renderRems() {
  const el = $('#rems'); if (!el) return;
  const items = rems.map((x, i) => ({ x, i, ri: remInfo(x) })).filter(o => !o.ri.off).sort((a, b) => (a.ri.left ?? 9e9) - (b.ri.left ?? 9e9));
  const due = items.filter(o => o.ri.due), rest = items.filter(o => !o.ri.due);
  el.innerHTML = (due.length ? `<b>Пора написать клиенту (${due.length})</b>${due.map(o => remRow(o.x, o.i)).join('')}` : '<p class="mut" style="margin:0">Сейчас никому писать не нужно.</p>')
    + (rest.length ? `<details style="margin-top:10px"><summary>Все напоминания (${rest.length})</summary>${rest.map(o => remRow(o.x, o.i)).join('')}</details>` : '');
}
function notifyDue() {
  const due = rems.filter(x => { const r = remInfo(x); return !r.off && r.due; });
  if (!due.length) return;
  const txt = due.slice(0, 3).map(x => F(x, 'Клиент') + ': ' + F(x, 'Что')).join('; ');
  toast('Пора написать: ' + txt, 5000);
  if (NATIVE) return;
  try { if (Notification.permission === 'granted') navigator.serviceWorker.ready.then(r => r.showNotification('Клиенты: пора написать клиентам', { body: txt, icon: 'icon-192.png', tag: 'due' })); } catch {}
}
function remForm(p) {
  const c = p.cid ? byId(p.cid) : null;
  openDlg(`<h2 style="margin-top:0">Напоминание</h2>${p.heard ? `<p class="mut">Услышал: «${esc(p.heard)}»</p>` : ''}
    <label for="rm1">Клиент</label><input type="text" id="rm1" list="rm-names" value="${esc(c ? c.short : '')}"><datalist id="rm-names">${contacts.map(x => `<option value="${esc(x.short)}">`).join('')}</datalist>
    <label for="rm2">Что</label><input type="text" id="rm2" value="${esc(p.what || '')}" placeholder="Чистка кондиционера / хлор для бассейна">
    <label for="rm3">Как часто</label><input type="text" id="rm3" list="rm-ev" value="${esc(p.every || '6 мес')}"><datalist id="rm-ev"><option value="30 дней"><option value="2 недели"><option value="3 мес"><option value="6 мес"><option value="1 год"></datalist>
    <label for="rm4">Последний раз (когда делали / привозили)</label><input type="text" id="rm4" value="${esc(fmtD(new Date()))}">
    <label for="rm5">Напомнить за (дней)</label><input type="text" id="rm5" value="7" inputmode="numeric">
    <label for="rm6">Что привезти / заказать</label><input type="text" id="rm6" placeholder="Хлор 10 кг, альгицид 1 л">
    <label for="rm7">Остаток / заметки</label><input type="text" id="rm7" placeholder="Осталось на 3 недели">
    <p class="mut">Попадёт в лист «Напоминания» и в Google Календарь. Когда подойдёт срок, придёт письмо и уведомление календаря.</p>
    <div class="row"><button class="pri" id="rm-ok">Сохранить</button><button id="rm-x">Отмена</button></div>`);
  $('#rm-x').onclick = closeDlg;
  $('#rm-ok').onclick = async () => {
    const row = { 'Клиент': $('#rm1').value.trim(), 'Что': $('#rm2').value.trim(), 'Как часто': $('#rm3').value.trim(), 'Последний раз': $('#rm4').value.trim(), 'Напомнить за (дней)': $('#rm5').value.trim(), 'Что привезти / заказать': $('#rm6').value.trim(), 'Остаток / заметки': $('#rm7').value.trim(), 'Статус': 'Активно' };
    if (!row['Клиент'] || !row['Что']) { toast('Нужны клиент и что делать'); return; }
    if (!addInterval(new Date(), row['Как часто'])) { toast('Не понял «как часто». Пример: 6 мес, 1 год, 30 дней'); return; }
    const nx = addInterval(new Date(parseDate(row['Последний раз']) || Date.now()), row['Как часто']); row['Следующий раз'] = fmtD(nx);
    S.sheets = S.sheets || {}; const sh = S.sheets[SH.r] ||= [['Клиент', 'Что', 'Как часто', 'Последний раз', 'Следующий раз', 'Напомнить за (дней)', 'Что привезти / заказать', 'Остаток / заметки', 'Статус']];
    sh.push(sh[0].map(h => row[h] || ''));
    S.outbox.push({ sheet: SH.r, row }); await save(); rebuild(); renderPlan(); closeDlg(); toast('Напоминание сохранено'); sync(false);
  };
}
async function remDone(i) {
  const x = rems[i]; if (!x) return;
  const sh = S.sheets[SH.r], head = sh[0], li = head.indexOf('Последний раз'), today = fmtD(new Date());
  const r = sh.find((row, k) => k > 0 && row[head.indexOf('Клиент')] === F(x, 'Клиент') && row[head.indexOf('Что')] === F(x, 'Что'));
  if (r && li >= 0) r[li] = today;
  S.outbox.push({ action: 'setCell', sheet: SH.r, match: { 'Клиент': F(x, 'Клиент'), 'Что': F(x, 'Что') }, set: { 'Последний раз': today } });
  await save(); rebuild(); renderPlan(); toast('Отмечено. Следующий раз: ' + fmtD(remInfo(rems[i]).next)); sync(false);
}
function remToPlan(i) {
  const x = rems[i], c = contacts.find(c => refersTo(F(x, 'Клиент'), c)), bring = F(x, 'Что привезти');
  planForm({ cid: c ? c.id : '', what: F(x, 'Что') + (bring ? '. Привезти: ' + bring : '') });
  if (!c) $('#pl3').value = F(x, 'Клиент');
}

function renderToday() {
  const el = $('#today'); if (!el) return;
  const td = fmtD(new Date());
  const pl = plan.filter(x => F(x, 'Дата') === td && !/сделан|готов|отмен/i.test(F(x, 'Статус'))).sort((a, b) => F(a, 'Время').localeCompare(F(b, 'Время')));
  const due = rems.filter(x => { const r = remInfo(x); return !r.off && r.due && !/пример/i.test(Object.values(x).join(' ')); });
  const bd = $('#badge'); bd.hidden = !due.length; bd.textContent = due.length;
  el.innerHTML = `<b>Сегодня</b>` + (pl.length ? pl.map(x => `<div class="face"><div class="t"><b>${esc(F(x, 'Время') || '—')}</b> ${esc(F(x, 'Что сделать'))}<div class="mut">${esc([F(x, 'Кого'), F(x, 'Адрес')].filter(Boolean).join(' · '))}</div></div></div>`).join('') : '<div class="mut">Дел на сегодня нет.</div>')
    + (due.length ? `<div class="ask" style="margin-bottom:0"><a href="#" id="go-plan">Пора написать клиентам: ${due.length}</a></div>` : '');
  const g = $('#go-plan'); if (g) g.onclick = e => { e.preventDefault(); show('pln'); };
}
/* ---------- backup ---------- */
async function exportFaces() {
  const json = JSON.stringify({ v: 1, faces, at: Date.now() });
  if (NATIVE) return nativeSave('podskazchik-lica-' + fmtD(new Date()) + '.json', json);
  const blob = new Blob([json], { type: 'application/json' });
  const a = document.createElement('a'); a.href = URL.createObjectURL(blob); a.download = 'podskazchik-lica-' + new Date().toLocaleDateString('ru-RU') + '.json'; a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 5000);
}
async function importFaces(file) {
  const j = JSON.parse(await file.text()); let n = 0;
  for (const f of j.faces || []) if (f.id && f.cid && f.d) { await facePut(f); n++; }
  faces = await facesAll(); renderPeople(); toast('Восстановлено: ' + n);
}

/* ---------- UI wiring ---------- */
function show(v) {
  document.querySelectorAll('nav button').forEach(b => b.setAttribute('aria-current', b.dataset.v === v)); scrollTo(0, 0);
  if (v === 'pln') renderPlan();
  ['rec', 'ppl', 'pln', 'set'].forEach(x => { $('#v-' + x).hidden = x !== v; });
  if (v !== 'rec') stopLive();
}
document.querySelector('nav').onclick = e => { const b = e.target.closest('button'); if (b) show(b.dataset.v); };
$('#b-live').onclick = startLive; $('#b-stop').onclick = stopLive; $('#b-grab').onclick = grabFrame;
$('#b-flip').onclick = () => { facing = facing === 'environment' ? 'user' : 'environment'; stopLive(); startLive(); };
$('#b-shot').onclick = () => $('#f-shot').click(); $('#b-gal').onclick = () => $('#f-gal').click();
$('#f-shot').onchange = e => { if (e.target.files.length) handleImages([...e.target.files]); e.target.value = ''; };
$('#f-gal').onchange = e => { const fs = [...e.target.files], v = fs.find(f => f.type.startsWith('video')); if (v) handleVideo(v); else if (fs.length) handleImages(fs); e.target.value = ''; };
$('#b-vrec').onclick = () => $('#f-vrec').click();
$('#f-vrec').onchange = e => { if (e.target.files[0]) handleVideo(e.target.files[0]); e.target.value = ''; };
document.addEventListener('click', e => {
  const t = e.target.closest('[data-teach],[data-wrong],[data-say],[data-job],[data-open],[data-delf],[data-plan],[data-web],[data-done],[data-cphoto],[data-rem],[data-rplan],[data-rdone]'); if (!t) return;
  if (t.dataset.rem) return remForm({ cid: t.dataset.rem });
  if (t.dataset.rplan) return remToPlan(+t.dataset.rplan);
  if (t.dataset.rdone) return remDone(+t.dataset.rdone);
  if (t.dataset.cphoto) { const f = faces.find(f => f.id === t.dataset.cphoto); if (f) { queuePhoto(f.cid, f.thumb); toast('Фото уйдёт в Google Контакт'); } return; }
  if (t.dataset.plan) return planForm({ cid: t.dataset.plan });
  if (t.dataset.web) return research(t.dataset.web);
  if (t.dataset.done) return planDone(+t.dataset.done);
  if (t.dataset.teach) teach(+t.dataset.teach);
  else if (t.dataset.wrong) wrong(+t.dataset.wrong);
  else if (t.dataset.say) speak(voiceText(byId(t.dataset.say)));
  else if (t.dataset.job) jobForm(t.dataset.job);
  else if (t.dataset.open) openPerson(t.dataset.open);
  else if (t.dataset.delf) { const cid = faces.find(f => f.id === t.dataset.delf)?.cid; faceDel(t.dataset.delf).then(facesAll).then(f => { faces = f; renderPeople(); openPerson(cid); }); }
});
$('#q').oninput = renderPeople;
$('#b-mic').onclick = listen; $('#b-mic2').onclick = listen; $('#b-addplan').onclick = () => planForm({}); $('#b-addrem').onclick = () => remForm({});
$('#s-tpl').onchange = e => { S.settings.tpl = e.target.value; save(); };
$('#b-notif').onclick = () => { if (NATIVE) { scheduleNative().then(() => toast('Уведомления включены')); return; } try { Notification.requestPermission().then(r => toast(r === 'granted' ? 'Уведомления включены' : 'Уведомления не разрешены')); } catch { toast('Уведомления недоступны'); } };
$('#b-new').onclick = () => newPersonForm('', null, id => openPerson(id));
$('#s-url').onchange = e => { setLink(e.target.value); save(); };
$('#s-photo').onchange = e => { S.settings.photo = e.target.checked; save(); };
$('#s-voice').onchange = e => { S.settings.voice = e.target.checked; save(); };
$('#s-thr').oninput = e => { S.settings.thr = +e.target.value; $('#thr-v').textContent = S.settings.thr.toFixed(2); save(); };
$('#b-sync').onclick = () => { setLink($('#s-url').value); save().then(() => sync(true)); };
$('#b-gear').onclick = () => show('set');
$('#go-set').onclick = e => { e.preventDefault(); show('set'); };
$('#b-xlsx').onclick = () => $('#f-xlsx').click();
$('#f-xlsx').onchange = e => { if (e.target.files[0]) importXlsx(e.target.files[0]).catch(err => toast('Ошибка: ' + err.message)); e.target.value = ''; };
$('#b-exp').onclick = exportFaces; $('#b-imp').onclick = () => $('#f-imp').click();
$('#f-imp').onchange = e => { if (e.target.files[0]) importFaces(e.target.files[0]).catch(err => toast('Ошибка: ' + err.message)); e.target.value = ''; };
$('#b-wipe').onclick = () => openDlg(`<h2 style="margin-top:0">Удалить все лица?</h2><p>Все запомненные фото и отпечатки лиц будут стёрты из телефона. Таблица не изменится.</p><div class="row"><button class="danger" id="w-ok">Удалить</button><button id="w-x">Отмена</button></div>`)
  && ($('#w-x').onclick = closeDlg, $('#w-ok').onclick = async () => { await facesClear(); faces = []; renderPeople(); closeDlg(); toast('Лица удалены'); });
function codeWithKey() {
  if (!S.settings.key) { const a = new Uint8Array(12); crypto.getRandomValues(a); S.settings.key = Array.from(a, b => b.toString(36).padStart(2, '0')).join('').slice(0, 20); $('#s-key').value = S.settings.key; save(); }
  return codeText.replace('ПОМЕНЯЙТЕ-ЭТОТ-КЛЮЧ', S.settings.key);
}
let codeText = '';
$('#b-copy').onclick = () => { const t = codeWithKey(); $('#code').textContent = t; navigator.clipboard.writeText(t).then(() => toast('Код скопирован, ключ уже вписан'), () => toast('Выделите код вручную')); };
$('#s-url').addEventListener('change', () => { if (S.settings.url && S.settings.key) sync(true); });
function applyConnect(url) {
  const m = String(url || '').match(/[?#&]u=([^&#]+)[^#]*?[&]k=([^&#]+)/) || String(url || '').match(/[?#&]k=([^&#]+)[^#]*?[&]u=([^&#]+)/);
  if (!m) return false;
  const u = decodeURIComponent(/[?#&]u=([^&#]+)/.exec(url)[1]), k = decodeURIComponent(/[?#&]k=([^&#]+)/.exec(url)[1]);
  if (!/^https:\/\/script\.google(usercontent)?\.com\//.test(u)) return false;
  S.settings.url = u; S.settings.key = k; $('#s-url').value = u + '?key=' + k;
  save().then(() => sync(true)); toast('Таблица подключена'); return true;
}
function setLink(v) {
  v = String(v || '').trim(); const m = v.match(/[?&]key=([^&#]+)/);
  if (m) S.settings.key = decodeURIComponent(m[1]);
  S.settings.url = v.replace(/[?&]key=[^&#]+/, '').replace(/\?$/, '');
  $('#s-url').value = S.settings.url && S.settings.key ? S.settings.url + '?key=' + S.settings.key : S.settings.url;
}
let instEv; addEventListener('beforeinstallprompt', e => { e.preventDefault(); instEv = e; if (!NATIVE) $('#b-inst').hidden = false; });
$('#b-inst').onclick = () => instEv && instEv.prompt();
addEventListener('online', () => sync(false));
$('#ver').textContent = VERSION;

/* ---------- start ---------- */
(async () => {
  try {
    const saved = await kvGet('state'); if (saved) S = { ...S, ...saved, settings: { ...S.settings, ...saved.settings } };
    faces = await facesAll();
  } catch (e) { toast('Хранилище недоступно: ' + e.message, 5000); }
  rebuild(); renderPeople(); showSyncInfo(); $('#tip').hidden = faces.length > 2;
  if (/[#&]k=/.test(location.hash) && applyConnect(location.hash)) history.replaceState(null, '', location.pathname);
  $('#s-url').value = S.settings.url ? S.settings.url + (S.settings.key ? '?key=' + S.settings.key : '') : ''; $('#s-tpl').value = S.settings.tpl; $('#s-voice').checked = S.settings.voice; $('#s-photo').checked = S.settings.photo;
  $('#s-thr').value = S.settings.thr; $('#thr-v').textContent = (+S.settings.thr).toFixed(2);
  st(contacts.length ? contacts.length + ' чел.' : 'нет данных');
  fetch('apps-script.gs').then(r => r.text()).then(t => { codeText = t; $('#code').textContent = S.settings.key ? t.replace('ПОМЕНЯЙТЕ-ЭТОТ-КЛЮЧ', S.settings.key) : t; }).catch(() => {});
  if (navigator.storage?.persist) navigator.storage.persist();
  if (!NATIVE && 'serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(() => {});
  if (!S.synced || Date.now() - S.synced > 3 * 3600e3) sync(false);
  loadModels().catch(e => st('модели не загрузились'));
  renderPlan(); notifyDue();

})();
}
