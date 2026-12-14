// HA TV Hub remote admin. Talks only to the TV's /api endpoints.
const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];

const ICONS = {
  up: '<svg viewBox="0 0 24 24"><path d="m6 15 6-6 6 6"/></svg>',
  down: '<svg viewBox="0 0 24 24"><path d="m6 9 6 6 6-6"/></svg>',
  remove: '<svg viewBox="0 0 24 24"><path d="M6 6l12 12M18 6 6 18"/></svg>',
};

// ------------------------------------------------------------------ api

async function api(path, body) {
  const opts = body === undefined
    ? { credentials: 'same-origin' }
    : { method: 'POST', credentials: 'same-origin', headers: { 'Content-Type': 'application/json', 'X-TVHub': '1' }, body: JSON.stringify(body) };
  const res = await fetch(`/api/${path}`, opts);
  if (res.status === 401) { showSignIn(); throw new Error('Sign in first'); }
  const type = res.headers.get('content-type') || '';
  const data = type.includes('json') ? await res.json() : await res.text();
  if (!res.ok) throw new Error((data && data.error) || `The TV answered ${res.status}`);
  return data;
}

function toast(text, error = false) {
  const t = $('#toast');
  t.textContent = text;
  t.classList.toggle('error', error);
  t.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => t.classList.remove('show'), 2600);
}

const command = (cmd) => api('command', cmd).catch((e) => toast(e.message, true));
const sendKey = (key) => api('key', { key }).catch((e) => toast(e.message, true));

function showSignIn() {
  $('#app').hidden = true;
  $('#signin').hidden = false;
}

// ------------------------------------------------------------------ navigation

const pages = { now: initNow, home: initHome, screensaver: initScreensaver, voice: initVoice, popups: initPopups, device: initDevice, about: initAbout, logs: loadLogs };
const started = new Set();

function route() {
  const name = (location.hash || '#now').slice(1);
  const page = pages[name] ? name : 'now';
  $$('.page').forEach((p) => p.classList.toggle('active', p.dataset.page === page));
  $$('.rail a[data-page]').forEach((a) => {
    const on = a.dataset.page === page;
    a.classList.toggle('active', on);
    if (on) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
  });
  if (!started.has(page) || page === 'logs') {
    started.add(page);
    Promise.resolve(pages[page]()).catch((e) => {
      started.delete(page);
      toast(e.message, true);
    });
  }
  live.update();
  voiceLive.update();
}

// ------------------------------------------------------------------ status

let status = null;

async function refreshStatus() {
  try {
    status = await api('status');
  } catch { return; }
  const s = status;
  $('#rail-name').textContent = s.device.name.replace(/ TV Hub$/, '');
  $('#user-name').textContent = s.user;
  document.title = `${s.device.name.replace(/ TV Hub$/, '')} · HA TV Hub`;
  $('#rail-led').classList.toggle('on', s.state.screen);
  $('#screen-led').classList.toggle('on', s.state.screen);
  $('#power-btn').classList.toggle('on', !!s.state.screen);
  $('#power-label').textContent = s.state.screen ? 'Turn off' : 'Turn on';
  $('#now-app').textContent = s.state.screensaver ? 'Screensaver' : (s.state.screen ? (s.state.foreground_label || 'Home screen') : 'Screen off');
  $('#shot-empty').hidden = s.permissions.screenshots;

  const health = [
    [s.ha.token, 'Home Assistant', s.ha.token ? s.ha.url : 'Not signed in: show the pairing code from Device'],
    [s.links.esphome ? s.links.esphome_clients > 0 : s.links.mqtt_connected,
      s.links.esphome ? 'ESPHome' : 'MQTT',
      s.links.esphome ? (s.links.esphome_clients > 0 ? 'Home Assistant is connected' : 'Waiting for Home Assistant to connect') : (s.links.mqtt_connected ? 'Connected to the broker' : 'Not connected')],
    [s.permissions.accessibility, 'Accessibility service', s.permissions.accessibility ? 'Home button, remote keys and live view' : 'Off · open TV Hub settings → Permissions'],
    [s.permissions.dpad, 'Remote keys', s.permissions.dpad ? 'D-pad and OK work' : 'Needs Android 13 and the accessibility service'],
  ];
  renderHealth($('#health'), health);
  const m = s.media || {};
  $('#now-media').textContent = m.state && m.state !== 'idle' && m.title
    ? ` ${m.state === 'playing' ? 'playing' : 'paused'}: ${m.title}${m.artist ? `, ${m.artist}` : ''}` : '';
  // Without the accessibility service, only media, volume and Home work from here.
  const noA11y = !s.permissions.dpad;
  $('.dpad')?.classList.toggle('off', noA11y);
  $$('.keys [data-key="back"]').forEach((b) => b.classList.toggle('off', !s.permissions.accessibility));
  $('.dpad')?.setAttribute('title', noA11y ? 'Needs the accessibility service (Android 13 or newer)' : '');
  renderHealth($('#perms'), (s.permission_list || []).map((p) => [p.granted, p.title, p.granted ? p.unlocks : `${p.unlocks} Open TV Hub settings → Permissions on your TV.`]));
  $('#device-line').textContent = `${s.device.model}, Android ${s.device.android}, app ${s.device.app_version}, ${s.device.ip || 'no network'}`;
  $('#token-line').textContent = s.ha.token
    ? 'This TV has its own Home Assistant token. Revoke it any time in your HA profile under Security.'
    : 'This TV has no Home Assistant token. Show the pairing code and scan it with your phone.';
}

function renderHealth(ul, items) {
  ul.innerHTML = '';
  for (const [ok, title, detail] of items) {
    const li = document.createElement('li');
    li.innerHTML = `<span class="mark ${ok ? 'ok' : 'bad'}"></span><span><span class="t"></span><small></small></span>`;
    $('.t', li).textContent = title;
    $('small', li).textContent = detail;
    ul.append(li);
  }
}

// ------------------------------------------------------------------ live view

const live = {
  timer: null,
  busy: false,
  url: null,
  update() {
    const want = $('#live').checked && !document.hidden && $('.page.active')?.dataset.page === 'now';
    if (want && !this.timer) { this.tick(); this.timer = setInterval(() => this.tick(), 1500); }
    if (!want && this.timer) { clearInterval(this.timer); this.timer = null; }
  },
  async tick() {
    if (this.busy || status?.permissions?.screenshots === false) return;
    this.busy = true;
    try {
      const res = await fetch(`/api/screenshot?w=1280&t=${Date.now()}`, { credentials: 'same-origin' });
      if (res.status === 401) { showSignIn(); return; }
      if (res.ok) {
        const url = URL.createObjectURL(await res.blob());
        $('#shot').src = url;
        if (this.url) URL.revokeObjectURL(this.url);
        this.url = url;
      }
    } catch { /* the next tick tries again */ } finally { this.busy = false; }
  },
};

// ------------------------------------------------------------------ apps & entities

let appsCache = null;
async function getApps(force = false) {
  if (!appsCache || force) appsCache = await api('apps');
  return appsCache;
}
const iconUrl = (pkg) => `/api/apps/icon?pkg=${encodeURIComponent(pkg)}`;

let entitiesLoaded = false;
let entityIndex = {};
async function loadEntities() {
  if (entitiesLoaded) return;
  entitiesLoaded = true;
  try {
    const list = await api('ha/entities');
    entityIndex = Object.fromEntries(list.map((e) => [e.entity_id, e]));
    $('#entities').innerHTML = list.map((e) => `<option value="${esc(e.entity_id)}">${esc(e.name)}</option>`).join('');
    if (layout) renderTiles();
  } catch { entitiesLoaded = false; }
}

// Material Design Icons, the set Home Assistant uses (same font as the TV).
let mdiMap = null;
let mdiNames = [];
async function loadMdi() {
  if (mdiMap) return mdiMap;
  const text = await (await fetch('/static/mdi-map.txt')).text();
  mdiMap = new Map();
  for (const line of text.split('\n')) {
    const i = line.indexOf(' ');
    if (i > 0) mdiMap.set(line.slice(0, i), String.fromCodePoint(parseInt(line.slice(i + 1), 16)));
  }
  mdiNames = [...mdiMap.keys()];
  return mdiMap;
}
function iconHtml(icon) {
  if (!icon) return '';
  if (icon.startsWith('mdi:')) return `<span class="mdi" aria-hidden="true">${esc(mdiMap?.get(icon.slice(4)) || '•')}</span>`;
  return `<span class="emoji" aria-hidden="true">${esc(icon)}</span>`;
}

const esc = (s) => String(s ?? '').replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

// ------------------------------------------------------------------ Now page

function initNow() {
  $$('[data-key]').forEach((b) => b.addEventListener('click', () => sendKey(b.dataset.key)));
  $('#live').addEventListener('change', () => live.update());
  $('#type-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const text = $('#type-text').value;
    if (!text) return;
    try {
      await api('text', { text });
      toast('Sent to the TV');
      $('#type-text').value = '';
    } catch (err) { toast(err.message, true); }
  });

  document.addEventListener('keydown', (e) => {
    if ($('.page.active')?.dataset.page !== 'now') return;
    if (e.target.closest('input, select, textarea')) return;
    const map = { ArrowUp: 'up', ArrowDown: 'down', ArrowLeft: 'left', ArrowRight: 'right', Enter: 'select', Backspace: 'back', Escape: 'back', ' ': 'play_pause' };
    if (map[e.key]) { e.preventDefault(); sendKey(map[e.key]); }
  });

  getApps().then((apps) => {
    const strip = $('#app-launch');
    for (const a of apps.filter((x) => !x.hidden).sort((x, y) => Number(y.pinned) - Number(x.pinned))) {
      const b = document.createElement('button');
      b.innerHTML = `<img loading="lazy" alt=""><span></span>`;
      $('img', b).src = iconUrl(a.package);
      $('span', b).textContent = a.label;
      b.addEventListener('click', () => command({ action: 'launch_app', package: a.package }).then(() => toast(`Opening ${a.label}`)));
      strip.append(b);
    }
  }).catch((e) => toast(e.message, true));
}

// ------------------------------------------------------------------ Home screen editor

let layout = null;

const THEMES = [
  { id: 'dusk', name: 'Dusk', bg: 'linear-gradient(105deg,#091220,transparent),radial-gradient(circle at 72% 28%,#ffe4b7 0 6%,transparent 7%),linear-gradient(#263a62,#ffbc8c 38%,#474461 40%,#0a101e 72%)', card: '#192639', border: '1px solid #ffffff22', radius: '6px' },
  { id: 'classic', name: 'Classic', bg: 'linear-gradient(#0b1424, #060a12)', card: 'rgba(255,255,255,.16)', radius: '6px' },
  { id: 'glass', name: 'Glass', bg: 'radial-gradient(circle at 15% 20%, rgba(91,140,255,.6), transparent 55%), radial-gradient(circle at 85% 85%, rgba(255,143,177,.5), transparent 50%), linear-gradient(#2b3a55, #151b2b)', card: 'rgba(255,255,255,.22)', border: '1px solid rgba(255,255,255,.35)', radius: '8px' },
  { id: 'aurora', name: 'Aurora', bg: 'radial-gradient(circle at 20% 15%, rgba(52,211,153,.55), transparent 55%), radial-gradient(circle at 75% 10%, rgba(139,92,246,.5), transparent 50%), linear-gradient(#050b1a, #02040a)', card: 'rgba(255,255,255,.13)', border: '1px solid rgba(255,255,255,.16)', radius: '7px' },
  { id: 'minimal', name: 'Minimal black', bg: '#000', card: '#121212', border: '1px solid #2a2a2a', radius: '3px' },
  { id: 'seasonal', name: 'Seasonal', bg: 'radial-gradient(circle at 85% 10%, rgba(225,29,72,.45), transparent 50%), radial-gradient(circle at 15% 90%, rgba(251,191,36,.35), transparent 50%), linear-gradient(#0e2a1f, #1c0a0c)', card: 'rgba(255,255,255,.15)', border: '1px solid rgba(253,230,138,.25)', radius: '7px' },
];

const SECTION_NAMES = {
  glance: 'At a glance',
  favourites: 'Favourite apps',
  rooms: 'Rooms',
  music: 'Music',
  tiles: 'Home Assistant tiles',
  dashboards: 'Dashboards and settings',
  apps: 'All apps',
};

async function initHome() {
  loadEntities();
  const [cfg, apps] = await Promise.all([api('launcher'), getApps(true)]);
  const shown = cfg.sections || Object.keys(SECTION_NAMES);
  layout = {
    ...cfg,
    title: cfg.title || '',
    weather_entity: cfg.weather_entity || '',
    theme: cfg.theme || 'classic',
    wallpaper: cfg.wallpaper || '',
    accent: cfg.accent || '',
    card_size: cfg.card_size || 'medium',
    sectionList: [...shown.map((id) => ({ id, on: true })), ...Object.keys(SECTION_NAMES).filter((id) => !shown.includes(id)).map((id) => ({ id, on: false }))],
    glance: cfg.glance || [],
    tiles: cfg.tiles || [],
    dashboards: cfg.dashboards || [],
    rooms: cfg.rooms || [],
    pinned_apps: cfg.pinned_apps || [],
    hidden_apps: cfg.hidden_apps || [],
  };
  $('#l-title').value = layout.title;
  $('#l-weather').value = layout.weather_entity;
  $('#l-wallpaper').value = layout.wallpaper;
  $('#l-card').value = layout.card_size;
  $('#l-accent').value = layout.accent || '#f0a64a';
  $('#l-accent').dataset.set = layout.accent ? '1' : '';
  $('#l-accent').addEventListener('input', () => { $('#l-accent').dataset.set = '1'; });
  $('#l-accent-clear').addEventListener('click', () => { $('#l-accent').dataset.set = ''; toast('Accent follows the theme'); });

  renderThemes();
  renderSections();
  renderEntityRows('#l-glance', layout.glance, 'sensor.outside_temperature', 'Label (optional)', 'No chips yet.');
  renderTiles();
  renderDashboards();
  renderRooms();
  initSpeaker().catch(() => {});
  $('#l-music_player').value = layout.music_player || '';
  $('#l-music_player').addEventListener('input', (e) => { layout.music_player = e.target.value; });
  api('music').then((m) => {
    $('#ma-players').innerHTML = (m.players || []).map((p) => `<option value="${esc(p.entity_id)}">${esc(p.name)}</option>`).join('');
    $('#m-tv_player').value = m.tv_player_set || '';
    $('#m-url').value = m.url || '';
    $('#m-note').textContent = !m.available ? 'Music Assistant isn\'t set up in Home Assistant, so the Music rows stay hidden.'
      : m.tv_player ? `This TV is ${m.tv_player} in Music Assistant.`
      : `Once Music Assistant has found this TV it shows up there as "${m.tv_entity}", and the Music row plays on it.`;
    const save = () => api('music', { tv_player: $('#m-tv_player').value.trim(), url: $('#m-url').value.trim() }).catch((e) => toast(e.message, true));
    $('#m-tv_player').addEventListener('change', save);
    $('#m-url').addEventListener('change', save);
    $('#m-on_tv').value = m.on_tv || 'player';
    $('#m-on_tv').addEventListener('change', () => api('music', { on_tv: $('#m-on_tv').value }).then(() => toast('Saved')).catch((e) => toast(e.message, true)));
    const tokenStatus = (r) => { $('#m-token-status').textContent = r.api_status || (r.has_token ? 'Checking the token…' : 'No token: the queue shows only the next song.'); };
    tokenStatus(m);
    if (m.has_token) api('music', { test: true }).then(tokenStatus).catch(() => {});
    $('#m-token-save').addEventListener('click', async () => {
      const token = $('#m-token').value.trim();
      if (!token) { toast('Paste the token first', true); return; }
      try { const r = await api('music', { token }); $('#m-token').value = ''; tokenStatus(r); toast('Token saved'); } catch (e) { toast(e.message, true); }
    });
    $('#m-token-clear').addEventListener('click', async () => {
      try { tokenStatus(await api('music', { clear_token: true })); toast('Token removed'); } catch (e) { toast(e.message, true); }
    });
  }).catch(() => {});
  $('#add-room').addEventListener('click', () => { layout.rooms.push({ name: '', area: '', image: '', dashboard: '' }); renderRooms(true); });
  api('ha/areas').then((areas) => {
    $('#areas').innerHTML = areas.map((a) => `<option value="${esc(a.area_id)}">${esc(a.name)}</option>`).join('');
  }).catch(() => {});
  renderApps(apps);

  $('#add-glance').addEventListener('click', () => { layout.glance.push({ entity: '', name: '', icon: '' }); renderEntityRows('#l-glance', layout.glance, 'sensor.outside_temperature', 'Label (optional)', 'No chips yet.', true); });
  loadMdi().then(() => renderTiles());
  initTileEditor();
  api('settings').then((st) => { $('#l-kiosk').checked = st.dashboard_kiosk !== 'false'; });
  $('#l-kiosk').addEventListener('change', async () => {
    try { await api('settings', { dashboard_kiosk: String($('#l-kiosk').checked) }); toast('Saved. Reopen the dashboard on the TV.'); } catch (e) { toast(e.message, true); }
  });
  $('#add-dash').addEventListener('click', () => { layout.dashboards.push({ name: '', path: '' }); renderDashboards(true); });
  api('settings').then((st) => {
    const z = String(st.dashboard_zoom || '100');
    if (![...$('#dash-zoom').options].some((o) => o.value === z)) $('#dash-zoom').add(new Option(`${z}%`, z));
    $('#dash-zoom').value = z;
  }).catch(() => {});
  $('#dash-zoom').addEventListener('change', () => api('settings', { dashboard_zoom: $('#dash-zoom').value })
    .then(() => toast('Saved. Reopen the dashboard on the TV to see it.')).catch((e) => toast(e.message, true)));
  $('#save-home').addEventListener('click', saveHome);
}

function renderThemes() {
  const box = $('#themes');
  box.innerHTML = '';
  for (const t of THEMES) {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'theme';
    b.setAttribute('role', 'radio');
    b.setAttribute('aria-checked', String(layout.theme === t.id));
    b.innerHTML = '<div class="mini"><b></b><i></i><i></i><i></i><i></i></div><span></span>';
    const mini = $('.mini', b);
    mini.style.background = t.bg;
    for (const i of $$('i', mini)) {
      i.style.background = t.card;
      i.style.borderRadius = t.radius;
      if (t.border) i.style.border = t.border;
    }
    $('span', b).textContent = t.name;
    b.addEventListener('click', () => { layout.theme = t.id; renderThemes(); });
    box.append(b);
  }
}

function renderSections() {
  const box = $('#l-sections');
  box.innerHTML = '';
  layout.sectionList.forEach((sec, i) => {
    const row = document.createElement('div');
    row.className = 'row section';
    row.innerHTML = '<input type="checkbox"><span></span>';
    const cb = $('input', row);
    cb.checked = sec.on;
    cb.setAttribute('aria-label', `Show ${SECTION_NAMES[sec.id]}`);
    cb.addEventListener('change', () => { sec.on = cb.checked; });
    $('span', row).textContent = SECTION_NAMES[sec.id];
    const t = tools(layout.sectionList, i, renderSections);
    t.lastChild.remove(); // sections can be hidden but not removed
    row.append(t);
    box.append(row);
  });
}

function moveItem(list, i, d) {
  const j = i + d;
  if (j < 0 || j >= list.length) return;
  [list[i], list[j]] = [list[j], list[i]];
}

function tools(list, i, rerender) {
  const box = document.createElement('div');
  box.className = 'row-tools';
  for (const [name, label, fn] of [
    ['up', 'Move up', () => moveItem(list, i, -1)],
    ['down', 'Move down', () => moveItem(list, i, 1)],
    ['remove', 'Remove', () => list.splice(i, 1)],
  ]) {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'icon-btn';
    b.setAttribute('aria-label', label);
    b.innerHTML = ICONS[name];
    b.addEventListener('click', () => { fn(); rerender(); });
    box.append(b);
  }
  return box;
}

// ------------------------------------------------------------------ Dashboard picker

let dashListP = null;
const dashList = () => (dashListP ||= api('ha/dashboards').catch(() => { dashListP = null; return []; }));

/**
 * A list of Home Assistant's dashboards and their views, instead of typing a path.
 * onPick(path, label) runs on every choice; "Type a path…" keeps paths the list doesn't have.
 */
function dashPicker(current, onPick) {
  const sel = document.createElement('select');
  sel.setAttribute('aria-label', 'Dashboard');
  const fill = (list) => {
    const cur = current || '';
    let html = cur ? '' : '<option value="">Choose a dashboard…</option>';
    let found = !cur;
    for (const d of list) {
      html += `<optgroup label="${esc(d.name)}">`;
      html += `<option value="${esc(d.path)}" data-label="${esc(d.name)}">${esc(d.name)}</option>`;
      if (d.path === cur) found = true;
      for (const v of d.views || []) {
        html += `<option value="${esc(v.path)}" data-label="${esc(d.name + ' · ' + v.title)}">${esc(d.name)} › ${esc(v.title)}</option>`;
        if (v.path === cur) found = true;
      }
      html += '</optgroup>';
    }
    if (!found) html = `<option value="${esc(cur)}">${esc(cur)}</option>` + html;
    html += '<option value="__custom__">Type a path…</option>';
    sel.innerHTML = html;
    sel.value = cur;
  };
  fill([]);
  dashList().then(fill);
  sel.addEventListener('change', () => {
    if (sel.value === '__custom__') {
      const typed = (window.prompt('Dashboard path, for example /lovelace/living-room', current || '/lovelace/') || '').trim();
      if (typed) { current = typed; onPick(typed, ''); }
      dashList().then(fill);
      return;
    }
    current = sel.value;
    onPick(sel.value, sel.selectedOptions[0]?.dataset.label || '');
  });
  return sel;
}

function input(value, placeholder, onInput, extra = {}) {
  const el = document.createElement('input');
  el.value = value || '';
  el.placeholder = placeholder;
  Object.assign(el, extra);
  el.addEventListener('input', () => onInput(el.value));
  return el;
}

function renderEntityRows(sel, list, entityHint, nameHint, emptyText, focusLast = false) {
  const box = $(sel);
  const rerender = () => renderEntityRows(sel, list, entityHint, nameHint, emptyText);
  box.innerHTML = '';
  list.forEach((t, i) => {
    const row = document.createElement('div');
    row.className = 'row tile';
    const icon = input(t.icon, 'Auto', (v) => (t.icon = v), { className: 'icon' });
    icon.setAttribute('aria-label', 'Icon');
    icon.title = "Leave empty to use Home Assistant's icon, or type one such as mdi:sofa, or an emoji";
    const ent = input(t.entity, entityHint, (v) => (t.entity = v));
    ent.setAttribute('list', 'entities');
    ent.setAttribute('aria-label', 'Entity');
    const name = input(t.name, nameHint, (v) => (t.name = v), { className: 'name-input' });
    name.setAttribute('aria-label', 'Name');
    row.append(icon, ent, name, tools(list, i, rerender));
    box.append(row);
  });
  if (!list.length) box.innerHTML = `<p class="sub">${esc(emptyText)}</p>`;
  if (focusLast) $$('input[list]', box).pop()?.focus();
}

// ------------------------------------------------------------------ Tiles: visual editor

const ON_STATES = new Set(['on', 'open', 'playing', 'home', 'unlocked', 'heat', 'cool', 'heat_cool', 'auto']);
const ICON_PICKS = ['lightbulb', 'ceiling-light', 'lamp', 'floor-lamp', 'desk-lamp', 'led-strip-variant', 'string-lights', 'wall-sconce',
  'chandelier', 'television', 'sofa', 'bed', 'fan', 'ceiling-fan', 'air-conditioner', 'radiator', 'thermostat', 'fire', 'snowflake',
  'heat-wave', 'water-boiler', 'blinds', 'curtains', 'roller-shade', 'garage', 'door', 'gate', 'lock', 'speaker', 'power-socket-uk',
  'power-plug', 'robot-vacuum', 'washing-machine', 'kettle', 'coffee-maker', 'home', 'palette', 'script-text', 'movie-open',
  'gamepad-variant', 'cctv', 'doorbell', 'weather-night', 'white-balance-sunny', 'leaf', 'christmas-tree'];
let editing = -1;

function stateText(e) {
  if (!e || !e.entity_id) return '';
  const s = e.state === 'unavailable' ? 'Unavailable' : e.state.replace(/_/g, ' ');
  return e.unit ? `${s} ${e.unit}` : s.charAt(0).toUpperCase() + s.slice(1);
}

function tileIcon(t) {
  const e = entityIndex[t.entity];
  return t.icon || e?.icon || 'mdi:help-circle-outline';
}

function renderTiles() {
  const grid = $('#l-tiles');
  grid.innerHTML = '';
  layout.tiles.forEach((t, i) => {
    const e = entityIndex[t.entity];
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'tile-card';
    b.classList.toggle('on', ON_STATES.has(e?.state));
    b.classList.toggle('editing', i === editing);
    b.classList.toggle('missing', !!t.entity && entitiesLoaded && !e);
    b.setAttribute('aria-pressed', String(i === editing));
    b.innerHTML = `<span class="tc-icon">${iconHtml(tileIcon(t))}</span>
      <span class="tc-name">${esc(t.name || e?.name || t.entity || 'New tile')}</span>
      <span class="tc-state">${esc(t.entity && !e && entitiesLoaded ? 'Not found in Home Assistant' : stateText(e))}</span>`;
    b.addEventListener('click', () => { editing = i === editing ? -1 : i; renderTiles(); renderTileEditor(true); });
    grid.append(b);
  });
  const add = document.createElement('button');
  add.type = 'button';
  add.className = 'tile-card add';
  add.innerHTML = `<span class="tc-icon">${iconHtml('mdi:plus')}</span><span class="tc-name">Add tile</span>`;
  add.addEventListener('click', () => {
    layout.tiles.push({ entity: '', name: '', icon: '' });
    editing = layout.tiles.length - 1;
    renderTiles();
    renderTileEditor(true);
  });
  grid.append(add);
}

function renderIconPicks(query) {
  const box = $('#te-picks');
  const q = query.replace(/^mdi:/, '').trim().toLowerCase();
  const names = q ? mdiNames.filter((n) => n.includes(q)).slice(0, 72) : ICON_PICKS;
  box.innerHTML = '';
  for (const n of names) {
    const b = document.createElement('button');
    b.type = 'button';
    b.className = 'icon-pick';
    b.title = `mdi:${n}`;
    b.setAttribute('aria-label', n.replace(/-/g, ' '));
    b.innerHTML = iconHtml(`mdi:${n}`);
    b.addEventListener('click', () => {
      const t = layout.tiles[editing];
      t.icon = `mdi:${n}`;
      $('#te-icon').value = t.icon;
      updateTileEditor();
    });
    box.append(b);
  }
  if (q && !names.length) box.innerHTML = '<p class="sub">No icon by that name.</p>';
}

function updateTileEditor() {
  const t = layout.tiles[editing];
  if (!t) return;
  const e = entityIndex[t.entity];
  $('#te-name').placeholder = e?.name || 'Name from Home Assistant';
  $('#te-icon').placeholder = e?.icon ? `Home Assistant's: ${e.icon}` : "Home Assistant's icon";
  $('#te-preview').innerHTML = iconHtml(tileIcon(t));
  $('#te-found').textContent = !t.entity ? 'Start typing a name, like "kitchen light", and pick from the list.'
    : e ? `${e.name}: ${stateText(e)}` : (entitiesLoaded ? 'No entity with this ID in Home Assistant.' : '');
  renderTiles();
}

function renderTileEditor(focus = false) {
  const ed = $('#tile-editor');
  const t = layout.tiles[editing];
  ed.hidden = !t;
  if (!t) return;
  $('#te-title').textContent = `Tile ${editing + 1} of ${layout.tiles.length}`;
  $('#te-entity').value = t.entity;
  $('#te-name').value = t.name || '';
  $('#te-icon').value = t.icon || '';
  $('#te-left').disabled = editing === 0;
  $('#te-right').disabled = editing === layout.tiles.length - 1;
  renderIconPicks(t.icon?.startsWith('mdi:') ? '' : '');
  updateTileEditor();
  if (focus) (t.entity ? $('#te-name') : $('#te-entity')).focus();
}

function initTileEditor() {
  const cur = () => layout.tiles[editing];
  $('#te-entity').addEventListener('input', (ev) => { cur().entity = ev.target.value.trim(); updateTileEditor(); });
  $('#te-name').addEventListener('input', (ev) => { cur().name = ev.target.value; updateTileEditor(); });
  $('#te-icon').addEventListener('input', (ev) => {
    // Typing searches. An exact icon name ("sofa" or "mdi:sofa") or an emoji is used straight away.
    const v = ev.target.value.trim();
    const name = v.replace(/^mdi:/, '');
    if (!v) cur().icon = '';
    else if (mdiMap?.has(name)) cur().icon = `mdi:${name}`;
    else if (!/[a-z0-9]/i.test(v)) cur().icon = v;
    renderIconPicks(v);
    updateTileEditor();
  });
  $('#te-auto').addEventListener('click', () => { cur().icon = ''; $('#te-icon').value = ''; renderIconPicks(''); updateTileEditor(); });
  const move = (d) => {
    const j = editing + d;
    if (j < 0 || j >= layout.tiles.length) return;
    [layout.tiles[editing], layout.tiles[j]] = [layout.tiles[j], layout.tiles[editing]];
    editing = j;
    renderTiles();
    renderTileEditor();
  };
  $('#te-left').addEventListener('click', () => move(-1));
  $('#te-right').addEventListener('click', () => move(1));
  $('#te-remove').addEventListener('click', () => {
    layout.tiles.splice(editing, 1);
    editing = -1;
    renderTiles();
    renderTileEditor();
    toast('Tile removed. Save the home screen to keep the change.');
  });
  $('#te-done').addEventListener('click', () => { editing = -1; renderTiles(); renderTileEditor(); });
}

function renderRooms(focusLast = false) {
  const box = $('#l-rooms');
  box.innerHTML = '';
  layout.rooms.forEach((r, i) => {
    const row = document.createElement('div');
    row.className = 'row room';
    const name = input(r.name, 'Living room', (v) => (r.name = v));
    const area = input(r.area, 'Area in Home Assistant', (v) => (r.area = v));
    area.setAttribute('list', 'areas');
    const image = input(r.image, '/local/rooms/living-room.jpg', (v) => (r.image = v));
    const dash = input(r.dashboard, 'Dashboard (optional)', (v) => (r.dashboard = v));
    [[name, 'Room name'], [area, 'Area'], [image, 'Photo'], [dash, 'Dashboard path']].forEach(([el, l]) => el.setAttribute('aria-label', l));
    row.append(name, area, image, dash, tools(layout.rooms, i, renderRooms));
    box.append(row);
  });
  if (!layout.rooms.length) box.innerHTML = '<p class="sub">No rooms yet.</p>';
  if (focusLast) $$('.row.room input', box).at(-4)?.focus();
}

function renderDashboards(focusLast = false) {
  const box = $('#l-dash');
  box.innerHTML = '';
  layout.dashboards.forEach((d, i) => {
    const row = document.createElement('div');
    row.className = 'row dash';
    const name = input(d.name, 'Name', (v) => (d.name = v));
    const path = dashPicker(d.path, (v, label) => {
      d.path = v;
      if (!d.name && label) { d.name = label; name.value = label; }
    });
    name.setAttribute('aria-label', 'Dashboard name');
    row.append(name, path, tools(layout.dashboards, i, renderDashboards));
    box.append(row);
  });
  if (!layout.dashboards.length) box.innerHTML = '<p class="sub">No dashboards yet.</p>';
  if (focusLast) $$('.row.dash select', box).at(-1)?.focus();
}

function renderApps(apps) {
  const byPkg = Object.fromEntries(apps.map((a) => [a.package, a]));
  const fav = $('#l-fav');
  fav.innerHTML = '';
  layout.pinned_apps = layout.pinned_apps.filter((p) => byPkg[p]);
  layout.pinned_apps.forEach((pkg, i) => {
    const row = document.createElement('div');
    row.className = 'row fav';
    row.innerHTML = '<img alt=""><span></span>';
    $('img', row).src = iconUrl(pkg);
    $('span', row).textContent = byPkg[pkg].label;
    row.append(tools(layout.pinned_apps, i, () => renderApps(apps)));
    fav.append(row);
  });

  const grid = $('#l-apps');
  grid.innerHTML = '';
  for (const a of apps) {
    const pinned = layout.pinned_apps.includes(a.package);
    const hidden = layout.hidden_apps.includes(a.package);
    const tile = document.createElement('div');
    tile.className = 'app-tile' + (hidden ? ' hidden-app' : '');
    tile.innerHTML = `<img loading="lazy" alt=""><div class="name"></div><div class="flags">
      <button type="button" aria-pressed="${pinned}">Favourite</button><button type="button" aria-pressed="${hidden}">Hide</button></div>`;
    $('img', tile).src = iconUrl(a.package);
    $('.name', tile).textContent = a.label;
    const [favBtn, hideBtn] = $$('.flags button', tile);
    favBtn.addEventListener('click', () => {
      toggle(layout.pinned_apps, a.package);
      if (layout.pinned_apps.includes(a.package)) remove(layout.hidden_apps, a.package);
      renderApps(apps);
    });
    hideBtn.addEventListener('click', () => {
      toggle(layout.hidden_apps, a.package);
      if (layout.hidden_apps.includes(a.package)) remove(layout.pinned_apps, a.package);
      renderApps(apps);
    });
    grid.append(tile);
  }
}

const remove = (list, v) => { const i = list.indexOf(v); if (i >= 0) list.splice(i, 1); };
const toggle = (list, v) => (list.includes(v) ? remove(list, v) : list.push(v));

const cleanEntities = (list) => list
  .filter((t) => t.entity.trim())
  .map((t) => ({ entity: t.entity.trim(), name: t.name?.trim() || undefined, icon: t.icon?.trim() || undefined }));

async function saveHome() {
  const { sectionList, ...rest } = layout;
  const clean = {
    ...rest,
    title: $('#l-title').value.trim(),
    weather_entity: $('#l-weather').value.trim(),
    wallpaper: $('#l-wallpaper').value.trim(),
    accent: $('#l-accent').dataset.set ? $('#l-accent').value : '',
    card_size: $('#l-card').value,
    sections: sectionList.filter((x) => x.on).map((x) => x.id),
    sections_hidden: sectionList.filter((x) => !x.on).map((x) => x.id),
    music_player: (layout.music_player || '').trim() || undefined,
    glance: cleanEntities(layout.glance),
    tiles: cleanEntities(layout.tiles),
    dashboards: layout.dashboards.filter((d) => d.path.trim()).map((d) => ({ name: d.name.trim() || d.path.trim(), path: d.path.trim() })),
    rooms: layout.rooms.filter((r) => r.name.trim()).map((r) => ({
      name: r.name.trim(), area: r.area?.trim() || undefined, image: r.image?.trim() || undefined, dashboard: r.dashboard?.trim() || undefined,
    })),
  };
  try {
    await api('launcher', clean);
    $('#home-status').textContent = 'Saved. The TV shows the new home screen now.';
    toast('Home screen saved');
  } catch (e) { toast(e.message, true); }
}

// ------------------------------------------------------------------ Screensaver

const SS_FIELDS = ['clock_style', 'photo_seconds', 'photo_fit', 'ken_burns', 'image_refresh_seconds', 'camera_stream', 'overlay_position', 'idle_minutes', 'skip_when_playing', 'music_position'];
const SS_CHECKS = ['show_date', 'show_weather', 'show_glance', 'overlay_clock', 'show_music'];

async function initScreensaver() {
  loadEntities();
  const s = await api('screensaver');
  $$('#ss-mode input').forEach((r) => { r.checked = r.value === s.mode; r.addEventListener('change', ssMode); });
  for (const k of SS_FIELDS) { const el = $(`#ss-${k}`); if (el) el.value = String(s[k] ?? ''); }
  for (const k of SS_CHECKS) $(`#ss-${k}`).checked = !!s[k];
  $('#ss-url').value = s.url || '';
  const ssPick = dashPicker(s.mode === 'dashboard' ? (s.url || '') : '', (v) => { $('#ss-url').value = v; });
  ssPick.id = 'ss-dash-pick';
  $('#ss-url').after(ssPick);
  $('#ss-photos').value = (s.photos || []).join('\n');
  $('#ss-weather').value = s.weather_entity || '';
  $('#ss-music_players').value = (s.music_players || []).join(', ');
  $('#ss-dim').value = s.dim || 0;
  const dimOut = () => { $('#ss-dim-out').textContent = `${$('#ss-dim').value}%`; };
  $('#ss-dim').addEventListener('input', dimOut);
  dimOut();
  ssMode();

  const collect = () => {
    const body = {
      mode: $('#ss-mode input:checked')?.value || 'clock',
      url: $('#ss-url').value.trim(),
      photos: $('#ss-photos').value.split('\n').map((l) => l.trim()).filter(Boolean),
      weather_entity: $('#ss-weather').value.trim(),
      music_players: $('#ss-music_players').value.split(/[,\s]+/).map((v) => v.trim()).filter((v) => v.startsWith('media_player.')),
      dim: Number($('#ss-dim').value),
    };
    for (const k of SS_FIELDS) {
      const v = $(`#ss-${k}`).value;
      body[k] = v === 'true' ? true : v === 'false' ? false : (/^\d+$/.test(v) ? Number(v) : v);
    }
    for (const k of SS_CHECKS) body[k] = $(`#ss-${k}`).checked;
    return body;
  };

  $('#save-ss').addEventListener('click', async () => {
    try {
      await api('screensaver', collect());
      $('#ss-status').textContent = 'Saved.';
      toast('Screensaver saved');
    } catch (e) { toast(e.message, true); }
  });
  $('#ss-preview').addEventListener('click', async () => {
    try {
      await api('screensaver', collect());
      await api('command', { action: 'screensaver', state: 'on' });
      toast('Saved and started on the TV');
    } catch (e) { toast(e.message, true); }
  });
}

function ssMode() {
  const mode = $('#ss-mode input:checked')?.value || 'clock';
  $$('.ss-opts').forEach((el) => { el.hidden = !el.dataset.modes.split(' ').includes(mode); });
  $$('[data-not-modes]').forEach((el) => { el.hidden = el.dataset.notModes.split(' ').includes(mode); });
  const labels = { image: 'Image address', web: 'Page address', dashboard: 'Dashboard path', camera: 'Or a full stream address (rtsp:// or .m3u8)' };
  $('#ss-url-label').textContent = labels[mode] || 'Address';
  $('#ss-url').placeholder = mode === 'dashboard' ? '/lovelace/xmas' : mode === 'image' ? '/api/frigate/notifications/…/snapshot.jpg' : 'https://…';
  // Dashboards are picked from a list; other modes type an address.
  const pick = $('#ss-dash-pick');
  if (pick) { pick.hidden = mode !== 'dashboard'; $('#ss-url').hidden = mode === 'dashboard'; }
}

// ------------------------------------------------------------------ Pop-ups

async function initPopups() {
  const s = await api('settings');
  $('#cam-template').value = s.camera_url_template || '';
  $('#notify-form').addEventListener('submit', (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    command({ action: 'notify', title: f.get('title'), message: f.get('message'), duration: Number(f.get('duration')), position: f.get('position') })
      .then(() => toast('Shown on the TV'));
  });
  $('#camera-form').addEventListener('submit', (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    command({ action: 'camera', stream: f.get('stream'), title: f.get('title'), size: f.get('size'), duration: Number(f.get('duration')) })
      .then(() => toast('Camera opening on the TV'));
  });
  $('#save-cam').addEventListener('click', async () => {
    try {
      await api('settings', { camera_url_template: $('#cam-template').value.trim() });
      $('#cam-status').textContent = 'Saved.';
      toast('Camera template saved');
    } catch (e) { toast(e.message, true); }
  });
}

// ------------------------------------------------------------------ Device

const DEVICE_FIELDS = ['device_name', 'ha_url', 'integration', 'home_override', 'admin_port', 'mqtt_host', 'mqtt_port', 'mqtt_user'];

async function initSpeaker() {
  const show = (st) => {
    $('#sp-enabled').checked = st.enabled;
    $('#sp-wake').checked = st.wake_tv;
    $('#sp-unpaired').checked = st.unpaired_access;
    $('#sp-delay').value = st.output_delay_ms;
    $('#sp-server').value = st.server_url || '';
    $('#ss-status').textContent = !st.enabled ? 'Off.'
      : st.connected ? `Connected to ${st.server || 'Music Assistant'}${st.paired ? ', paired' : ', not paired yet'}.${st.title ? ` Playing ${st.title}${st.artist ? ` by ${st.artist}` : ''}.` : ''}`
      : st.listening ? (st.found && st.found.length ? `Found Music Assistant at ${st.found[0]}, connecting…` : 'Looking for Music Assistant on the network…') : "Couldn't start. See the Logs page.";
  };
  show(await api('sendspin'));
  $('#sp-save').addEventListener('click', async () => {
    try {
      show(await api('sendspin', {
        enabled: $('#sp-enabled').checked, wake_tv: $('#sp-wake').checked, unpaired_access: $('#sp-unpaired').checked,
        output_delay_ms: Number($('#sp-delay').value) || 0,
        server_url: $('#sp-server').value.trim(),
      }));
      toast('Speaker settings saved');
    } catch (e) { toast(e.message, true); }
  });
  $('#sp-token').addEventListener('click', async () => {
    try {
      const st = await api('sendspin?reveal=1');
      $('#sp-token-text').textContent = st.token || '';
      $('#sp-token-box').hidden = false;
    } catch (e) { toast(e.message, true); }
  });
  $('#sp-forget').addEventListener('click', async () => {
    if (!confirm('Forget every Music Assistant pairing? Home Assistant pairs the TV again on its own.')) return;
    try { show(await api('sendspin', { action: 'forget' })); toast('Pairings forgotten'); } catch (e) { toast(e.message, true); }
  });
}

async function initAbout() {
  const s = await api('status');
  const d = s.device || {};
  $('#ab-version').textContent = `Version ${d.app_version || '?'}`;
  const rows = [
    ['Name', d.name], ['Model', d.model], ['Android', d.android ? `${d.android} (API ${d.sdk})` : ''],
    ['Address', d.ip], ['Admin page', d.admin_url], ['ESPHome name', d.esphome_name],
    ['Running for', d.uptime_s != null ? fmtUptime(d.uptime_s) : ''],
  ].filter(([, v]) => v);
  $('#ab-device').innerHTML = rows.map(([k, v]) => `<dt>${esc(k)}</dt><dd>${esc(String(v))}</dd>`).join('');
  api('update').then((u) => {
    const ch = u.channel === 'beta' ? 'Beta' : 'Stable';
    $('#ab-update').textContent = u.available
      ? `${ch} channel. Version ${u.latest} is available.`
      : `${ch} channel. This is the latest version${u.latest ? ` (${u.latest})` : ''}.`;
  }).catch(() => { $('#ab-update').textContent = "Couldn't check for updates."; });
}

function fmtUptime(s) {
  const d = Math.floor(s / 86400), h = Math.floor(s / 3600) % 24, m = Math.floor(s / 60) % 60;
  return d ? `${d} d ${h} h` : h ? `${h} h ${m} min` : `${m} min`;
}

async function initKiosk() {
  const k = await api('kiosk');
  $('#k-enabled').checked = !!k.enabled;
  $('#k-page').value = k.page || '';
  const note = () => { $('#k-pin-note').textContent = k.has_pin ? 'A PIN is set. Type a new one to change it.' : 'No PIN yet: without one, holding Back for 3 seconds leaves kiosk mode.'; };
  note();
  // Pick from Home Assistant's dashboards; the text box stays for anything else.
  $('#k-page').hidden = true;
  $('#k-page').after(dashPicker(k.page || '', (v) => { $('#k-page').value = v; }));
  $('#save-kiosk').addEventListener('click', async () => {
    try {
      const body = { enabled: $('#k-enabled').checked, page: $('#k-page').value.trim() };
      const pin = $('#k-pin').value.trim();
      if (pin) {
        if (!/^\d{4,8}$/.test(pin)) { toast('Use 4 to 8 digits for the PIN', true); return; }
        body.pin = pin;
      }
      Object.assign(k, await api('kiosk', body));
      $('#k-pin').value = '';
      note();
      $('#k-status').textContent = k.enabled ? 'Kiosk mode is on.' : 'Kiosk mode is off.';
      toast('Kiosk mode saved');
    } catch (e) { toast(e.message, true); }
  });
}

async function initDevice() {
  initKiosk().catch(() => {});
  const s = await api('settings');
  for (const k of DEVICE_FIELDS) { const el = $(`#s-${k}`); if (el) el.value = s[k] ?? ''; }
  $('#s-mqtt_pass').placeholder = s.mqtt_pass_set ? 'Unchanged' : 'Not set';

  $('#save-dev').addEventListener('click', async () => {
    const body = {};
    for (const k of DEVICE_FIELDS) body[k] = $(`#s-${k}`).value.trim();
    const pass = $('#s-mqtt_pass').value;
    if (pass) body.mqtt_pass = pass;
    const portChanged = String(s.admin_port) !== body.admin_port;
    try {
      await api('settings', body);
      $('#s-mqtt_pass').value = '';
      $('#dev-status').textContent = portChanged
        ? `Saved. The admin page moves to port ${body.admin_port}.`
        : 'Saved.';
      toast('Device settings saved');
      if (portChanged && Number(body.admin_port) > 0) {
        setTimeout(() => { location.port = body.admin_port; }, 1500);
      }
      refreshStatus();
    } catch (e) { toast(e.message, true); }
  });

  const rb = await api('remote');
  $('#rb-events').checked = rb.events;
  const rbSummary = (events, n) => { $('#rb-summary').textContent = (events ? 'On' : 'Off') + (n ? ` · ${n} taken over` : ''); };
  rbSummary(rb.events, rb.capture.length);
  const chips = $('#rb-capture');
  chips.innerHTML = '';
  for (const b of rb.buttons) {
    const l = document.createElement('label');
    l.className = 'chip';
    l.innerHTML = `<input type="checkbox" value="${b}"> ${b.replace(/_/g, ' ')}`;
    l.querySelector('input').checked = rb.capture.includes(b);
    chips.append(l);
  }
  const rbPoll = setInterval(async () => {
    if ($('.page.active')?.dataset.page !== 'device' || !$('#rb-fold').open) return;
    try { const r = await api('remote'); $('#rb-last').textContent = r.last || 'none yet'; } catch { /* ignore */ }
  }, 1500);
  window.addEventListener('beforeunload', () => clearInterval(rbPoll));
  $('#rb-save').addEventListener('click', async () => {
    const capture = $$('#rb-capture input').filter((i) => i.checked).map((i) => i.value);
    try {
      await api('remote', { events: $('#rb-events').checked, capture });
      rbSummary($('#rb-events').checked, capture.length);
      toast('Remote buttons saved');
    } catch (e) { toast(e.message, true); }
  });

  const renderUp = (u) => {
    if (u.channel === 'play') {
      const line = $('#up-line');
      line.textContent = 'Installed version ' + u.current + '. Updates are managed by Google Play.';
      for (const id of ['up-channel', 'up-auto', 'up-check']) {
        $('#' + id).closest('.field-row, .checks, .actions').style.display = 'none';
      }
      return u;
    }
    $('#up-channel').value = u.channel;
    $('#up-auto').checked = u.auto;
    let line = `Installed: ${u.current}.`;
    if (u.checking) line += ' Checking for updates…';
    else if (u.downloading) line += ` Downloading the update: ${u.progress}%.`;
    else if (u.error) line += ` ${u.error}`;
    else if (u.available) line += ` ${u.latest} is available.`;
    else if (u.last_checked) line += ' Up to date.';
    if (u.available && !u.can_install) line += ' To install it, allow HA TV Hub to install apps (Settings, Apps, Special app access, Install unknown apps), or run the Update script again.';
    $('#up-line').textContent = line;
    $('#up-install').hidden = !u.available || u.downloading;
    $('#up-notes').hidden = !u.available;
    $('#up-notes').href = u.url;
    return u;
  };
  const upPoll = async () => {
    const u = renderUp(await api('update'));
    if (u.checking || u.downloading) setTimeout(upPoll, 1500);
  };
  const upSend = async (body) => {
    try { renderUp(await api('update', body)); setTimeout(upPoll, 800); } catch (e) { toast(e.message, true); }
  };
  upPoll();
  $('#up-channel').addEventListener('change', () => upSend({ channel: $('#up-channel').value, action: 'check' }));
  $('#up-auto').addEventListener('change', () => upSend({ auto: $('#up-auto').checked }));
  $('#up-check').addEventListener('click', () => upSend({ action: 'check' }));
  $('#up-install').addEventListener('click', () => upSend({ action: 'install' }));

  const renderEnc = (e) => {
    $('#enc-line').textContent = e.enabled
      ? 'The connection to Home Assistant is encrypted. Home Assistant set the key automatically, or you can copy it here if you add the TV by hand.'
      : 'Not encrypted yet. Home Assistant sets a key automatically the next time it connects (Home Assistant 2025.11 or newer). You can also create one here and paste it into Home Assistant.';
    $('#enc-show').hidden = !e.enabled;
    if (e.key) { $('#enc-key').textContent = e.key; $('#enc-key-box').hidden = false; }
  };
  renderEnc(await api('encryption'));
  $('#enc-show').addEventListener('click', async () => renderEnc(await api('encryption?reveal=1')));
  $('#enc-copy').addEventListener('click', () => navigator.clipboard?.writeText($('#enc-key').textContent).then(() => toast('Key copied')));
  $('#enc-new').addEventListener('click', async () => {
    const msg = 'Create a new key? Home Assistant will lose its connection to this TV until you enter the new key there (Settings, Devices and services, ESPHome, this TV, Reconfigure).';
    if (!window.confirm(msg)) return;
    try { renderEnc(await api('encryption', { action: 'generate' })); toast('New key created. Enter it in Home Assistant.'); } catch (e) { toast(e.message, true); }
  });

  $('#import').addEventListener('change', async (e) => {
    const file = e.target.files[0];
    if (!file) return;
    try {
      await api('import', JSON.parse(await file.text()));
      toast('Settings restored');
      started.clear();
    } catch (err) { toast(err.message || 'That file is not an HA TV Hub backup', true); }
    e.target.value = '';
  });
}

// ------------------------------------------------------------------ Logs

let logText = '';
async function loadLogs() {
  if (!loadLogs.bound) {
    loadLogs.bound = true;
    $('#refresh-logs').addEventListener('click', loadLogs);
    $('#log-filter').addEventListener('input', showLogs);
  }
  try {
    logText = await api('logs');
    showLogs();
  } catch (e) { toast(e.message, true); }
}

function showLogs() {
  const f = $('#log-filter').value.toLowerCase();
  const lines = logText.split('\n').filter((l) => !f || l.toLowerCase().includes(f));
  const pre = $('#logs');
  pre.textContent = lines.join('\n') || 'No log lines yet.';
  pre.scrollTop = pre.scrollHeight;
}

// ------------------------------------------------------------------ Voice

const V_CHECKS = ['enabled', 'wake_word_enabled', 'chime', 'remote_key'];
const PHASES = {
  idle: ['Idle', 'Press to ask Home Assistant something through the TV.'],
  waiting: ['Starting…', 'Asking Home Assistant to listen.'],
  listening: ['Listening', 'Speak now, near the TV.'],
  thinking: ['Thinking', 'Home Assistant is working on it.'],
  speaking: ['Answering', 'Playing the reply on the TV.'],
  error: ['Stopped', 'Something went wrong. The TV shows the reason.'],
};
const VAD_LABELS = { default: 'Default', relaxed: 'Relaxed (waits longer)', aggressive: 'Aggressive (stops sooner)' };
let assist = null;

function renderVoice(v) {
  const [title, hint] = PHASES[v.phase] || PHASES.idle;
  $('#v-phase').textContent = title;
  $('#v-hint').textContent = hint;
  const active = v.phase !== 'idle' && v.phase !== 'error';
  $('#v-talk').classList.toggle('on', active);
  $('#v-talk').setAttribute('aria-label', active ? 'Stop' : 'Talk to Assist');
  $('#v-level').value = Math.min(1, v.level * 4);
  $('#v-prob').value = v.probability;
  const words = v.active_wake_words || [];
  const chosen = (v.chosen_wake_words || []).length;
  renderHealth($('#v-health'), [
    [v.permission, v.permission ? 'Microphone allowed' : 'Microphone not allowed', v.permission ? 'The app can hear the room.' : 'Run the Update script again; it grants the microphone.'],
    [v.microphone, v.microphone ? 'Microphone found' : 'No built-in microphone found', v.microphone ? 'The TV reports a microphone it can record from.' : 'Wake words need a far-field mic. Push-to-talk may still work with a USB or remote mic.'],
    [v.esphome && v.ha_connected, v.ha_connected ? 'Connected to Home Assistant' : 'Not connected for voice', v.ha_connected ? 'Assist is ready.' : (v.esphome ? 'Reload the ESPHome integration for this TV once.' : 'Voice needs the ESPHome integration (Device page).')],
    [v.listening, v.listening ? 'Listening for wake words' : 'Not listening for wake words',
      v.listening ? `Say ${words.map((w) => `“${w}”`).join(' or ')}.`
        : (!v.wake_word_enabled ? 'Wake words are switched off. Push-to-talk still works.'
          : chosen ? 'Getting the wake word model ready.' : 'No wake word chosen. Push-to-talk only.')],
  ]);
}

const voiceLive = {
  timer: null,
  update() {
    const want = !document.hidden && $('.page.active')?.dataset.page === 'voice' && started.has('voice');
    if (want && !this.timer) this.timer = setInterval(() => this.tick(), 700);
    if (!want && this.timer) { clearInterval(this.timer); this.timer = null; }
  },
  async tick() {
    try { renderVoice(await api('voice')); } catch { /* next tick */ }
  },
};

function fillSelect(sel, options, value, label = (o) => o) {
  sel.innerHTML = '';
  for (const o of options) sel.append(new Option(label(o), o));
  sel.value = value;
}

function pipelineLabel(name) {
  return name === 'preferred' ? `Preferred${assist.preferred_name ? ` (${assist.preferred_name})` : ''}` : name;
}

function pipelineInfo(name) {
  const resolved = name === 'preferred' ? assist.preferred_name : name;
  const p = assist.pipelines.find((x) => x.name === resolved);
  if (!p) return '';
  const parts = [`Agent: ${p.agent || 'none'}`, `Speech-to-text: ${p.stt || 'none'}`, `Voice: ${p.tts ? p.tts + (p.voice ? ` (${p.voice})` : '') : 'none'}`];
  if (p.language) parts.push(`Language: ${p.language}`);
  return parts.join('. ') + '.';
}

function renderAssist() {
  const a = assist;
  $('#va-message').hidden = a.available;
  $('#va-message').textContent = a.message || '';
  $('#va-slots').hidden = !a.available;
  $('#va-edit').href = a.assistants_url;
  $$('#va-slots .slot').forEach((el, i) => {
    const s = a.slots[i] || {};
    const wake = $('.va-wake', el);
    const pipe = $('.va-pipe', el);
    el.hidden = !s.wake_word && !s.pipeline;
    if (s.wake_word) {
      const opts = [a.no_wake_word, ...s.wake_word.options.filter((o) => o !== a.no_wake_word)];
      fillSelect(wake, opts, s.wake_word.value, (o) => (o === a.no_wake_word ? (i === 0 ? 'None (push-to-talk only)' : 'None') : o));
    }
    if (s.pipeline) fillSelect(pipe, s.pipeline.options, s.pipeline.value, pipelineLabel);
    const info = () => { $('.pipe-info', el).textContent = pipelineInfo(pipe.value); };
    pipe.onchange = info;
    info();
  });
  const vad = $('#va-vad');
  vad.closest('label').hidden = !a.vad;
  if (a.vad) fillSelect(vad, a.vad.options, a.vad.value, (o) => VAD_LABELS[o] || o);
}

async function loadAssist() {
  try {
    assist = await api('voice/assist');
    renderAssist();
  } catch (e) {
    assist = null;
    $('#va-message').hidden = false;
    $('#va-message').textContent = `Couldn't read the voice settings from Home Assistant: ${e.message}`;
    $('#va-slots').hidden = true;
  }
}

async function initVoice() {
  const v = await api('voice');
  for (const k of V_CHECKS) $(`#v-${k}`).checked = !!v[k];
  $('#v-sensitivity').value = v.sensitivity;
  const sensOut = () => {
    const n = Number($('#v-sensitivity').value);
    $('#v-sens-out').textContent = n === 0 ? 'normal' : (n > 0 ? `+${n}` : `${n}`);
  };
  $('#v-sensitivity').addEventListener('input', sensOut);
  sensOut();
  renderVoice(v);
  loadAssist();

  $('#v-talk').addEventListener('click', async () => {
    const stop = $('#v-talk').classList.contains('on');
    try { await api('voice/talk', { stop }); } catch (e) { toast(e.message, true); }
  });
  $('#va-reload').addEventListener('click', () => loadAssist().then(() => toast('Reloaded from Home Assistant')));
  $('#save-voice').addEventListener('click', async () => {
    const local = { sensitivity: Number($('#v-sensitivity').value) };
    for (const k of V_CHECKS) local[k] = $(`#v-${k}`).checked;
    const save = $('#save-voice');
    save.disabled = true;
    try {
      renderVoice(await api('voice', local));
      if (assist?.available) {
        const slots = $$('#va-slots .slot').map((el) => ({ wake_word: $('.va-wake', el).value, pipeline: $('.va-pipe', el).value }));
        if (slots[1] && slots[0].wake_word === slots[1].wake_word && slots[0].wake_word !== assist.no_wake_word) {
          throw new Error('Choose two different wake words');
        }
        assist = await api('voice/assist', { slots, vad: $('#va-vad').value });
        renderAssist();
      }
      $('#v-status').textContent = 'Saved.';
      toast('Voice settings saved');
    } catch (e) { toast(e.message, true); } finally { save.disabled = false; }
  });
  voiceLive.update();
}

// ------------------------------------------------------------------ start

document.addEventListener('click', (e) => {
  const b = e.target.closest('[data-cmd]');
  if (!b) return;
  command(JSON.parse(b.dataset.cmd)).then(() => toast('Sent to the TV'));
});
document.addEventListener('visibilitychange', () => { live.update(); voiceLive.update(); });
window.addEventListener('hashchange', route);

(async function start() {
  try {
    await api('session');
  } catch { return; }
  $('#signin').hidden = true;
  $('#app').hidden = false;
  await refreshStatus();
  setInterval(refreshStatus, 5000);
  route();
})();
