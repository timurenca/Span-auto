// Подсказчик: бесплатный «мост» между Google Таблицей, телефоном и интернетом.
// Работает на серверах Google бесплатно, даже когда телефон выключен.
//
// УСТАНОВКА (один раз, 5 минут):
// 1) Откройте таблицу «Знакомства и связи (Подсказчик)» > Расширения > Apps Script.
// 2) Удалите всё и вставьте этот код. В строке KEY придумайте свой ключ (любые буквы и цифры).
// 3) Слева «Сервисы» (+) > «People API» > «Добавить» (нужно для Google Контактов).
//    Вверху выберите функцию «setup» и нажмите «Выполнить». Разрешите доступ (это ваш собственный скрипт).
// 4) Развернуть > Новое развертывание > тип «Веб-приложение». Выполнять как: «Я». Доступ: «Все». Развернуть.
// 5) Скопируйте ссылку (…/exec) и ключ в приложение: Настройки > Google Таблица.
//
// Что делает скрипт:
// - отдаёт таблицу приложению и записывает в неё новых людей, работы и план;
// - пункты плана с датой ставит в ваш Google Календарь;
// - раз в час ищет новых людей в открытых новостях (Google Новости) и Википедии,
//   пишет «Справку», «О чём можно говорить», «Каких тем избегать» и присылает вам письмо;
// - заводит и обновляет людей в ваших Google Контактах (имя, телефон, адрес, заметки о работах, фото),
//   так что при звонке на телефоне сразу видно, кто это;
// - лист «Напоминания»: считает «Следующий раз» (чистка раз в полгода, химия раз в месяц и т.п.),
//   ставит его в Google Календарь с напоминанием и присылает письмо, когда пора написать клиенту.

const KEY = 'ПОМЕНЯЙТЕ-ЭТОТ-КЛЮЧ';
const CALENDAR = true;        // ставить план в Google Календарь
const EMAIL_NOTIFY = true;    // присылать письмо, когда найдена справка о человеке
const REFRESH_DAYS = 30;      // как часто обновлять справку о человеке
const PER_RUN = 12;           // сколько людей проверять за один запуск
const CONTACTS_SYNC = true;   // вести людей в Google Контактах
const CONTACTS_LABEL = 'Подсказчик';

function setup() {
  ScriptApp.getProjectTriggers().forEach(function (t) { ScriptApp.deleteTrigger(t); });
  ScriptApp.newTrigger('hourly').timeBased().everyHours(1).create();
  hourly();
}

function hourly() {
  try { reminders(); } catch (err) { console.log(err); }
  try { if (CONTACTS_SYNC) syncContacts(); } catch (err) { console.log(err); }
  researchAll();
}

/* ---------- приложение <-> таблица ---------- */
function doGet(e) {
  if (!e || !e.parameter || e.parameter.key !== KEY) return out_({ error: 'Неверный ключ' });
  const ss = SpreadsheetApp.getActive(), sheets = {};
  ss.getSheets().forEach(function (s) { if (s.getLastRow() > 0) sheets[s.getName()] = s.getDataRange().getDisplayValues(); });
  return out_({ sheets: sheets, updated: new Date().toISOString() });
}

function doPost(e) {
  let d;
  try { d = JSON.parse(e.postData.contents); } catch (err) { return out_({ error: 'Плохой запрос' }); }
  if (d.key !== KEY) return out_({ error: 'Неверный ключ' });
  let lock = LockService.getScriptLock(); lock.waitLock(20000);
  let res;
  try {
    if (d.action === 'append') res = append_(d.sheet, d.row);
    else if (d.action === 'setCell') res = setCell_(d.sheet, d.match, d.set);
    else if (d.action === 'setPhoto') res = setPhoto_(d.no, d.photo);
    else if (d.action === 'syncContacts') res = { ok: true, n: syncContacts() };
    else if (d.action === 'research') { lock.releaseLock(); lock = null; res = { ok: true, found: researchOne_(d.no) }; }
    else res = { error: 'Неизвестное действие' };
  } catch (err) { res = { error: String(err.message || err) }; }
  finally { if (lock) lock.releaseLock(); }
  return out_(res);
}

function append_(sheetName, data) {
  const ss = SpreadsheetApp.getActive(); let sh = ss.getSheetByName(sheetName);
  if (!sh) return { error: 'Нет листа ' + sheetName };
  const head = sh.getRange(1, 1, 1, sh.getLastColumn()).getDisplayValues()[0];
  const row = head.map(function (h) { return data[h] !== undefined ? data[h] : ''; });
  if (head[0] === '№' && !data['№']) {
    let max = 0;
    if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 1).getValues().forEach(function (r) { const n = parseInt(r[0], 10); if (!isNaN(n) && n > max) max = n; });
    row[0] = max + 1;
  }
  sh.appendRow(row);
  if (sheetName !== 'План' && CONTACTS_SYNC) { try { syncContacts(); } catch (err) {} }
  if (sheetName === 'Напоминания') { try { reminders(); } catch (err) {} }
  if (sheetName === 'План' && CALENDAR) { try { addToCalendar_(data); } catch (err) {} }
  return { ok: true, no: row[0] };
}

function setCell_(sheetName, match, set) {
  const sh = SpreadsheetApp.getActive().getSheetByName(sheetName); if (!sh) return { error: 'Нет листа ' + sheetName };
  const vals = sh.getDataRange().getDisplayValues(), head = vals[0];
  for (let i = 1; i < vals.length; i++) {
    const ok = Object.keys(match).every(function (k) { const c = head.indexOf(k); return c >= 0 && vals[i][c] === String(match[k]); });
    if (ok) { Object.keys(set).forEach(function (k) { const c = head.indexOf(k); if (c >= 0) sh.getRange(i + 1, c + 1).setValue(set[k]); }); if (sheetName === 'Напоминания') { try { reminders(); } catch (err) {} } return { ok: true }; }
  }
  return { ok: true, notFound: true };
}

function addToCalendar_(p) {
  const m = String(p['Дата'] || '').match(/(\d{1,2})\.(\d{1,2})\.(\d{4})/); if (!m) return;
  const t = String(p['Время'] || '').match(/(\d{1,2})[:.](\d{2})/);
  const title = (p['Что сделать'] || 'Дело') + (p['Кого / клиент'] ? ' — ' + p['Кого / клиент'] : '');
  const opts = { location: p['Адрес'] || '', description: 'Из приложения «Подсказчик». ' + (p['Заметки'] || '') };
  const cal = CalendarApp.getDefaultCalendar();
  if (t) { const s = new Date(+m[3], +m[2] - 1, +m[1], +t[1], +t[2]); cal.createEvent(title, s, new Date(s.getTime() + 3600e3), opts); }
  else cal.createAllDayEvent(title, new Date(+m[3], +m[2] - 1, +m[1]), opts);
}

/* ---------- справка о человеке из открытых источников (бесплатно) ---------- */
const AVOID = [
  [/pol[ií]tic|partido|senador|diputad|concejal|intendent|ministr|elecci|colorad|liberal|candidat/i, 'Политика: занимает должность или участвует в политике. Не спорьте о партиях и выборах, говорите уважительно.'],
  [/juicio|imputad|denuncia|detenid|fiscal[ií]a|esc[aá]ndalo|acusad|condena|estafa/i, 'Есть новости о судах или скандалах. Не упоминайте их.'],
  [/falleci|luto|sepelio|velorio/i, 'Недавно была утрата в семье? Будьте деликатны.'],
  [/iglesia|pastor|sacerdote|religi|evang[eé]l/i, 'Религия важна для него. Не шутите на эту тему.'],
];
const TALK = [
  [/golf/i, 'гольф'], [/f[uú]tbol|club olimpia|cerro porte|libertad|guaran[ií]/i, 'футбол'], [/tenis|p[aá]del/i, 'теннис, падел'],
  [/pesca|caza/i, 'рыбалка, охота'], [/asado|gastronom|restaurante|chef/i, 'еда, рестораны'], [/caball|ecuestre|rally|auto/i, 'машины, лошади, ралли'],
  [/empresa|empresari|inaugur|negocio|comercio|emprend/i, 'его бизнес и новые проекты'], [/premio|reconoc|galard/i, 'его награды и успехи'],
  [/m[uú]sica|cantante|concierto|banda/i, 'музыка'], [/arte|pintor|exposici/i, 'искусство'], [/ganad|estancia|agro|soja/i, 'сельское хозяйство, ферма'],
  [/construc|inmobiliar|edifici/i, 'стройка, недвижимость'], [/m[eé]dic|cl[ií]nica|doctor/i, 'медицина'], [/viaj|turism/i, 'путешествия'],
];

function researchAll() {
  const sh = SpreadsheetApp.getActive().getSheetByName('Контакты'); if (!sh || sh.getLastRow() < 2) return;
  const head = sh.getRange(1, 1, 1, sh.getLastColumn()).getDisplayValues()[0];
  const col = function (p) { return head.findIndex(function (h) { return h.indexOf(p) === 0; }); };
  const cUpd = col('Справка обновлена'); if (cUpd < 0) return;
  const vals = sh.getRange(2, 1, sh.getLastRow() - 1, head.length).getDisplayValues();
  let n = 0;
  for (let i = 0; i < vals.length && n < PER_RUN; i++) {
    const r = vals[i], name = (r[col('Имя')] + ' ' + r[col('Фамилия')]).trim();
    if (!name || /пример/i.test(r.join(' '))) continue;
    const last = r[cUpd] ? parseRu_(r[cUpd]) : 0;
    if (last && Date.now() - last < REFRESH_DAYS * 864e5) continue;
    researchRow_(sh, head, i + 2, r); n++;
  }
}

function researchOne_(no) {
  const sh = SpreadsheetApp.getActive().getSheetByName('Контакты');
  const head = sh.getRange(1, 1, 1, sh.getLastColumn()).getDisplayValues()[0];
  const vals = sh.getRange(2, 1, sh.getLastRow() - 1, head.length).getDisplayValues();
  for (let i = 0; i < vals.length; i++) if (String(vals[i][0]) === String(no)) return researchRow_(sh, head, i + 2, vals[i]);
  return false;
}

function researchRow_(sh, head, rowNum, r) {
  const col = function (p) { return head.findIndex(function (h) { return h.indexOf(p) === 0; }); };
  const name = (r[col('Имя')] + ' ' + r[col('Фамилия')]).replace(/\(.*?\)/g, '').trim();
  const city = (r[col('Город')] || '').split(',')[0].trim();
  const items = news_('"' + name + '"' + (city ? ' ' + city : '')).concat(city ? news_('"' + name + '"') : []);
  const seen = {}, uniq = items.filter(function (x) { if (seen[x.link]) return false; seen[x.link] = 1; return true; }).slice(0, 6);
  const wiki = wiki_(name);
  const text = uniq.map(function (x) { return x.title; }).join(' ') + ' ' + (wiki ? wiki.text : '');
  const avoid = AVOID.filter(function (a) { return a[0].test(text); }).map(function (a) { return a[1]; });
  const talk = TALK.filter(function (t) { return t[0].test(text); }).map(function (t) { return t[1]; });
  let info = '';
  if (wiki) info += 'Википедия: ' + wiki.title + ' — ' + wiki.text + ' ' + wiki.url + '\n';
  uniq.forEach(function (x) { info += '• ' + x.date + ' ' + x.title + ' ' + x.link + '\n'; });
  info = info ? 'Проверьте, тот ли это человек (бывают тёзки).\n' + info : 'В открытых новостях ничего не найдено.';
  const set = function (p, v) { const c = col(p); if (c >= 0) sh.getRange(rowNum, c + 1).setValue(v); };
  set('Справка из интернета', info.slice(0, 4000));
  set('О чём можно говорить', talk.length ? 'По новостям: ' + talk.join(', ') : '');
  set('Каких тем избегать', avoid.join('\n'));
  set('Справка обновлена', Utilities.formatDate(new Date(), Session.getScriptTimeZone(), 'dd.MM.yyyy'));
  const found = uniq.length > 0 || !!wiki;
  if (found && EMAIL_NOTIFY) {
    try {
      MailApp.sendEmail(Session.getEffectiveUser().getEmail(), 'Подсказчик: справка о ' + name,
        name + '\n\n' + (avoid.length ? 'ОСТОРОЖНО:\n' + avoid.join('\n') + '\n\n' : '') + (talk.length ? 'Можно поговорить: ' + talk.join(', ') + '\n\n' : '') + info);
    } catch (err) {}
  }
  return found;
}

function news_(q) {
  try {
    const url = 'https://news.google.com/rss/search?q=' + encodeURIComponent(q) + '&hl=es-419&gl=PY&ceid=PY:es-419';
    const xml = XmlService.parse(UrlFetchApp.fetch(url, { muteHttpExceptions: true }).getContentText());
    return xml.getRootElement().getChild('channel').getChildren('item').slice(0, 5).map(function (it) {
      const d = new Date(it.getChildText('pubDate'));
      return { title: it.getChildText('title'), link: it.getChildText('link'), date: isNaN(d) ? '' : Utilities.formatDate(d, Session.getScriptTimeZone(), 'dd.MM.yyyy') };
    });
  } catch (err) { return []; }
}

function wiki_(name) {
  try {
    const url = 'https://es.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=1&srsearch=' + encodeURIComponent('"' + name + '"');
    const j = JSON.parse(UrlFetchApp.fetch(url, { muteHttpExceptions: true }).getContentText());
    const h = j.query && j.query.search && j.query.search[0];
    if (!h || h.title.toLowerCase().indexOf(name.split(' ').pop().toLowerCase()) < 0) return null;
    return { title: h.title, text: h.snippet.replace(/<[^>]+>/g, ''), url: 'https://es.wikipedia.org/wiki/' + encodeURIComponent(h.title.replace(/ /g, '_')) };
  } catch (err) { return null; }
}

function parseRu_(s) { const m = String(s).match(/(\d{1,2})\.(\d{1,2})\.(\d{4})/); return m ? new Date(+m[3], +m[2] - 1, +m[1]).getTime() : 0; }
function out_(o) { return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON); }

/* ---------- Google Контакты (бесплатно, через People API) ---------- */
function contactsSheet_() {
  const sh = SpreadsheetApp.getActive().getSheetByName('Контакты');
  const head = sh.getRange(1, 1, 1, sh.getLastColumn()).getDisplayValues()[0];
  const col = function (p) { return head.findIndex(function (h) { return h.indexOf(p) === 0; }); };
  return { sh: sh, head: head, col: col };
}

function notesFor_(r, col) {
  const v = function (p) { const c = col(p); return c >= 0 ? String(r[c] || '').trim() : ''; };
  const name = (v('Имя') + ' ' + v('Фамилия')).trim();
  const jobs = [];
  const js = SpreadsheetApp.getActive().getSheetByName('История работ');
  if (js && js.getLastRow() > 1) {
    const jv = js.getDataRange().getDisplayValues(), jh = jv[0];
    const ci = jh.indexOf('Клиент'), di = jh.indexOf('Дата'), wi = jh.indexOf('Что делали'), ai = jh.findIndex(function (h) { return h.indexOf('Адрес') === 0; });
    const keys = [v('Имя'), name, (v('Фамилия') + ' ' + v('Имя')).trim(), String(r[0])].map(function (k) { return k.toLowerCase(); });
    for (let i = 1; i < jv.length; i++) if (keys.indexOf(String(jv[i][ci]).toLowerCase().trim()) >= 0) jobs.push(jv[i][di] + ': ' + jv[i][wi] + (ai >= 0 && jv[i][ai] ? ' (' + jv[i][ai] + ')' : ''));
  }
  const L = [];
  const add = function (label, val) { if (val) L.push(label + ': ' + val); };
  add('Происхождение', v('Происхождение')); add('Чем занимается', v('Профессия')); add('Мой клиент', v('Мой клиент'));
  if (jobs.length) L.push('Что делали:\n' + jobs.slice(-8).join('\n'));
  add('Что ему нужно', v('Что нужно ему')); add('Спросить при встрече', v('О чём спросить')); add('Осторожно', v('Каких тем избегать'));
  add('Можно поговорить', v('О чём можно говорить')); add('Приметы', v('Как узнать')); add('Заметки', v('Заметки'));
  L.push('(из таблицы «Подсказчик», №' + r[0] + ')');
  return L.join('\n');
}

function labelId_() {
  const cache = PropertiesService.getScriptProperties(); let id = cache.getProperty('labelId');
  if (id) return id;
  const groups = People.ContactGroups.list({ pageSize: 200 }).contactGroups || [];
  const g = groups.filter(function (x) { return x.name === CONTACTS_LABEL; })[0] || People.ContactGroups.create({ contactGroup: { name: CONTACTS_LABEL } });
  cache.setProperty('labelId', g.resourceName); return g.resourceName;
}

function personFor_(r, col) {
  const v = function (p) { const c = col(p); return c >= 0 ? String(r[c] || '').trim() : ''; };
  const p = { names: [{ givenName: v('Имя').replace(/\s*\(.*?\)\s*/g, ''), familyName: v('Фамилия'), middleName: v('Отчество') }], biographies: [{ value: notesFor_(r, col), contentType: 'TEXT_PLAIN' }] };
  const tel = v('Телефон').replace(/[^\d+]/g, '');
  if (tel.length > 6) p.phoneNumbers = [{ value: tel, type: 'mobile' }];
  if (v('Адрес')) p.addresses = [{ formattedValue: v('Адрес'), type: 'home' }];
  if (v('Профессия')) p.occupations = [{ value: v('Профессия') }];
  return p;
}

// Заводит новых людей и обновляет заметки у уже заведённых. Возвращает число изменённых.
function syncContacts() {
  const t = contactsSheet_(), cId = t.col('Google Контакт'), cUpd = t.col('Справка обновлена');
  if (cId < 0 || t.sh.getLastRow() < 2) return 0;
  const vals = t.sh.getRange(2, 1, t.sh.getLastRow() - 1, t.head.length).getDisplayValues();
  const props = PropertiesService.getScriptProperties(); let n = 0;
  for (let i = 0; i < vals.length && n < 40; i++) {
    const r = vals[i];
    if (!(r[t.col('Имя')] || r[t.col('Фамилия')]) || /пример/i.test(r.join(' '))) continue;
    const person = personFor_(r, t.col), hash = Utilities.base64Encode(Utilities.computeDigest(Utilities.DigestAlgorithm.MD5, JSON.stringify(person), Utilities.Charset.UTF_8));
    const rn = r[cId];
    if (rn && props.getProperty('h:' + rn) === hash) continue;
    let saved;
    if (rn) {
      try {
        const cur = People.People.get(rn, { personFields: 'metadata' });
        person.etag = cur.etag;
        saved = People.People.updateContact(person, rn, { updatePersonFields: 'names,phoneNumbers,addresses,biographies,occupations' });
      } catch (err) { saved = null; }
    }
    if (!saved) {
      saved = People.People.createContact(person);
      try { People.ContactGroups.Members.modify({ resourceNamesToAdd: [saved.resourceName] }, labelId_()); } catch (err) {}
      t.sh.getRange(i + 2, cId + 1).setValue(saved.resourceName);
    }
    props.setProperty('h:' + saved.resourceName, hash); n++;
  }
  return n;
}

// Фото лица из приложения ставится на контакт (только когда вы отметили человека сами).
function setPhoto_(no, photo) {
  const t = contactsSheet_(), cId = t.col('Google Контакт');
  const vals = t.sh.getRange(2, 1, t.sh.getLastRow() - 1, t.head.length).getDisplayValues();
  for (let i = 0; i < vals.length; i++) if (String(vals[i][0]) === String(no)) {
    let rn = vals[i][cId];
    if (!rn) { syncContacts(); rn = t.sh.getRange(i + 2, cId + 1).getDisplayValue(); }
    if (!rn) return { error: 'Контакт не создан' };
    People.People.updateContactPhoto({ photoBytes: String(photo).replace(/^data:image\/\w+;base64,/, '') }, rn);
    return { ok: true };
  }
  return { error: 'Нет человека №' + no };
}

/* ---------- Напоминания: обслуживание и расходники ---------- */
function addInterval_(d, txt) {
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

function reminders() {
  const sh = SpreadsheetApp.getActive().getSheetByName('Напоминания'); if (!sh || sh.getLastRow() < 2) return;
  const vals = sh.getDataRange().getDisplayValues(), head = vals[0];
  const c = function (p) { return head.findIndex(function (h) { return h.indexOf(p) === 0; }); };
  const props = PropertiesService.getScriptProperties(), tz = Session.getScriptTimeZone();
  const today = new Date(); today.setHours(0, 0, 0, 0);
  const due = [];
  for (let i = 1; i < vals.length; i++) {
    const r = vals[i], who = r[c('Клиент')], what = r[c('Что')];
    if (!who || !what || /пауза|закрыт|отмен/i.test(r[c('Статус')])) continue;
    const last = parseRu_(r[c('Последний раз')]);
    let next = last ? addInterval_(new Date(last), r[c('Как часто')]) : (parseRu_(r[c('Следующий раз')]) ? new Date(parseRu_(r[c('Следующий раз')])) : null);
    if (!next) continue;
    const ns = Utilities.formatDate(next, tz, 'dd.MM.yyyy');
    if (ns !== r[c('Следующий раз')]) sh.getRange(i + 1, c('Следующий раз') + 1).setValue(ns);
    const before = parseInt(r[c('Напомнить за')], 10) || 7, id = who + '|' + what + '|' + ns;
    const bring = r[c('Что привезти')];
    if (CALENDAR && !/пример/i.test(r.join(' ')) && !props.getProperty('cal:' + id)) {
      try {
        const ev = CalendarApp.getDefaultCalendar().createAllDayEvent('Напомнить: ' + what + ' — ' + who, next, { description: 'Из «Подсказчика». ' + (bring ? 'Привезти / заказать: ' + bring + '. ' : '') + (r[c('Остаток')] || '') });
        ev.removeAllReminders(); ev.addPopupReminder(Math.min(before, 28) * 1440); ev.addPopupReminder(9 * 60);
        props.setProperty('cal:' + id, ev.getId());
      } catch (err) {}
    }
    const daysLeft = Math.round((next - today) / 864e5);
    if (daysLeft <= before && !props.getProperty('mail:' + id) && !/пример/i.test(r.join(' '))) {
      due.push((daysLeft < 0 ? 'ПРОСРОЧЕНО ' + (-daysLeft) + ' дн.: ' : daysLeft === 0 ? 'СЕГОДНЯ: ' : 'через ' + daysLeft + ' дн. (' + ns + '): ') + who + ' — ' + what + (bring ? '. Привезти / заказать: ' + bring : ''));
      props.setProperty('mail:' + id, '1');
    }
  }
  if (due.length && EMAIL_NOTIFY) {
    try { MailApp.sendEmail(Session.getEffectiveUser().getEmail(), 'Подсказчик: пора написать клиентам (' + due.length + ')', due.join('\n\n') + '\n\nОткройте приложение: вкладка «План» > «Скоро».'); } catch (err) {}
  }
}
