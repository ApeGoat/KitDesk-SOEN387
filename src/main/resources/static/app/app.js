// Kit Desk test client. Plain JavaScript, no framework, no build step.
//
// This page is only a client of the API: it sends requests and shows the answers. It holds no
// business rules. Every check (dates, limits, availability, who may do what) happens in the
// service, so anything tried here is still refused by the API if it isn't allowed.
//
// Security notes:
// - The login token is kept in a variable only (not localStorage), so a refresh logs you out
//   and other scripts on the origin can't read it later.
// - Text from the API is always put on the page as text (textContent), never parsed as HTML, so a value
//   like a model name can't inject markup or script.
'use strict';

const state = {
  token: null,
  role: null,
  email: null,
  lastWrite: null,   // the last state-changing request, for "send again with the same key"
};

// --- tiny DOM helper -----------------------------------------------------------------------

/** el('td', {class: 'x'}, 'text', childNode...): builds an element; strings become text nodes. */
function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (k === 'onclick') node.addEventListener('click', v);
    else if (v !== undefined && v !== null && v !== false) node.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined) continue;
    node.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return node;
}

const $ = (id) => document.getElementById(id);

function show(id, visible) { $(id).hidden = !visible; }

// --- calling the API -------------------------------------------------------------------------

/**
 * Sends one request and shows it in the "Last API call" panel. Returns {status, body}.
 * key: Idempotency-Key for writes. version: If-Match-Version for cancel/pickup/return.
 * quiet: a background reload after a change; it leaves the panel showing the change itself
 * (unless it fails).
 */
async function api(method, path, { body, key, version, token = state.token, remember = false, quiet = false } = {}) {
  const headers = { Accept: 'application/json' };
  if (token) headers.Authorization = 'Bearer ' + token;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  if (version !== undefined) headers['If-Match-Version'] = String(version);

  let response;
  try {
    response = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  } catch (e) {
    banner('error', 'Could not reach the service: ' + e.message);
    return { status: 0, body: null };
  }
  const text = await response.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* not JSON */ }

  const correlationId = response.headers.get('X-Correlation-Id');
  if (remember) {
    state.lastWrite = { method, path, body, key, version };
    $('replay').disabled = false;
  }
  if (quiet && response.ok) return { status: response.status, body: json };
  showLast({ method, path, key, version, status: response.status, correlationId, json, text });

  if (response.status >= 400) {
    const what = json && json.code ? `${json.code}: ${json.message}` : `HTTP ${response.status}`;
    banner('error', `${method} ${path} → ${response.status} ${what}` + (correlationId ? ` (correlation id ${correlationId})` : ''));
  } else {
    banner('ok', `${method} ${path} → ${response.status}` + (correlationId ? ` (correlation id ${correlationId})` : ''));
  }
  return { status: response.status, body: json };
}

function showLast({ method, path, key, version, status, correlationId, json, text }) {
  const lines = [`${method} ${path}`];
  if (key) lines.push(`Idempotency-Key: ${key}`);
  if (version !== undefined) lines.push(`If-Match-Version: ${version}`);
  lines.push('', `→ ${status}   X-Correlation-Id: ${correlationId ?? '-'}`, '');
  lines.push(json ? JSON.stringify(json, null, 2) : (text || '(no body)'));
  $('last').textContent = lines.join('\n');
}

function banner(kind, message) {
  const b = $('banner');
  b.className = kind;
  b.textContent = message;
  b.hidden = false;
}

const newKey = () => crypto.randomUUID();

// --- login -----------------------------------------------------------------------------------

async function login(email, password) {
  const r = await api('POST', '/auth/login', { body: { email, password }, token: null });
  if (r.status !== 200) return;
  state.token = r.body.token;
  state.role = r.body.role;
  state.email = email;
  $('who-text').textContent = `${email} · ${state.role}`;
  show('who', true);
  show('login-view', false);
  show('console', true);
  if (state.role === 'STAFF') {
    show('staff-view', true);
    loadAll();
    loadEmails();
  } else {
    show('student-view', true);
    loadMine();
  }
}

function logout() {
  Object.assign(state, { token: null, role: null, email: null, lastWrite: null });
  $('replay').disabled = true;
  for (const id of ['who', 'student-view', 'staff-view', 'console']) show(id, false);
  show('login-view', true);
  for (const id of ['units', 'mine', 'all', 'emails']) $(id).replaceChildren();
}

// --- student: find and book --------------------------------------------------------------------

async function searchUnits(quiet = false) {
  const from = $('from').value;
  const to = $('to').value;
  const category = $('category').value;
  const target = $('units');
  target.replaceChildren();

  const models = await api('GET', '/models' + (category ? '?category=' + encodeURIComponent(category) : ''), { quiet });
  if (models.status !== 200) return;
  let anyFree = false;
  for (const model of models.body.models) {
    const path = `/models/${encodeURIComponent(model.id)}/units?availableFrom=${from}&availableTo=${to}`;
    const units = await api('GET', path, { quiet });
    if (units.status !== 200) return;   // e.g. a bad range: the error banner says why
    if (units.body.units.length === 0) continue;
    anyFree = true;
    target.append(el('div', { class: 'model' }, `${model.name} (${model.category})`));
    target.append(table(['Unit', ''], units.body.units.map((u) => [
      u.assetTag,
      el('button', { type: 'button', onclick: () => book(u.id, from, to) }, `Book ${from} → ${to}`),
    ])));
  }
  if (!anyFree) target.append(el('p', { class: 'empty' }, 'No unit is free for every one of those days.'));
}

async function book(unitId, startDate, endDate) {
  const r = await api('POST', '/reservations', {
    body: { unitId, startDate, endDate }, key: newKey(), remember: true,
  });
  if (r.status === 201) {
    loadMine(true);
    searchUnits(true);
  }
}

async function loadMine(quiet = false) {
  const r = await api('GET', '/reservations', { quiet });
  if (r.status !== 200) return;
  $('mine').replaceChildren(reservationTable(r.body.reservations, false));
}

// --- staff -------------------------------------------------------------------------------------

async function loadAll(quiet = false) {
  const params = new URLSearchParams();
  if ($('staff-status').value) params.set('status', $('staff-status').value);
  if ($('staff-overdue').checked) params.set('overdue', 'true');
  const r = await api('GET', '/reservations' + (params.size ? '?' + params : ''), { quiet });
  if (r.status !== 200) return;
  $('all').replaceChildren(reservationTable(r.body.reservations, true));
}

async function loadEmails(quiet = false) {
  const r = await api('GET', '/notifications?status=' + encodeURIComponent($('email-status').value), { quiet });
  if (r.status !== 200) return;
  const rows = r.body.notifications.map((n) => [
    el('span', { class: 'status ' + n.status }, n.status),
    n.type, n.recipient, n.reservationId, String(n.attemptCount), n.lastError ?? '',
    n.status === 'FAILED'
      ? el('button', { type: 'button', class: 'small', onclick: () => retryEmail(n.id) }, 'Retry')
      : '',
  ]);
  $('emails').replaceChildren(rows.length
    ? table(['Status', 'Type', 'To', 'Reservation', 'Attempts', 'Last error', ''], rows)
    : el('p', { class: 'empty' }, 'None.'));
}

async function retryEmail(id) {
  await api('POST', `/notifications/${encodeURIComponent(id)}/retry`);
  loadEmails(true);
}

// --- reservations table and its actions ---------------------------------------------------------

function reservationTable(reservations, asStaff) {
  if (reservations.length === 0) return el('p', { class: 'empty' }, 'None.');
  const headers = ['Status', 'Unit', 'Model', 'Dates', 'Version'];
  if (asStaff) headers.push('Student');
  headers.push('');
  return table(headers, reservations.map((r) => {
    const status = el('span', { class: 'status ' + r.status }, r.status,
      r.overdue ? el('span', { class: 'overdue' }, ' · OVERDUE') : null);
    const row = [status, r.assetTag, r.modelName, `${r.startDate} → ${r.endDate}`, String(r.version)];
    if (asStaff) row.push(r.student ? `${r.student.name} (${r.student.email})` : '');
    row.push(actions(r, asStaff));
    return row;
  }));
}

/** The buttons offered for a reservation. Offering one doesn't make it allowed: the API decides. */
function actions(r, asStaff) {
  const buttons = [];
  const act = (label, action) => el('button', {
    type: 'button', class: 'small', onclick: () => change(r.id, action, r.version),
  }, label);
  if (r.status === 'RESERVED') {
    buttons.push(act('Cancel', 'cancel'));
    if (asStaff) buttons.push(act('Pick up', 'pickup'));
  }
  if (r.status === 'PICKED_UP' && asStaff) buttons.push(act('Return', 'return'));
  return el('span', {}, buttons);
}

async function change(reservationId, action, version) {
  await api('POST', `/reservations/${encodeURIComponent(reservationId)}/${action}`, {
    key: newKey(), version, remember: true,
  });
  refresh();
}

/** Reloads the visible list after a change, without hiding the change's own answer. */
function refresh() {
  if (state.role === 'STAFF') loadAll(true);
  else if (state.role) loadMine(true);
}

// --- demo buttons --------------------------------------------------------------------------------

/**
 * Sends the last change again with the SAME Idempotency-Key and body. The service answers with
 * the result it saved the first time (same status, same body) instead of doing it twice.
 */
async function replay() {
  const w = state.lastWrite;
  if (!w) return;
  await api(w.method, w.path, { body: w.body, key: w.key, version: w.version });
  refresh();
}

/**
 * Changes one character of the token's signature and calls the API with it. The signature no
 * longer matches, so the service refuses it with 401, whatever the token claims to be.
 */
async function forgedCall() {
  const parts = state.token.split('.');
  const sig = parts[2];
  const last = sig.slice(-1) === 'A' ? 'B' : 'A';
  parts[2] = sig.slice(0, -1) + last;
  await api('GET', '/reservations', { token: parts.join('.') });
}

// --- generic table ---------------------------------------------------------------------------------

function table(headers, rows) {
  return el('table', {},
    el('thead', {}, el('tr', {}, headers.map((h) => el('th', {}, h)))),
    el('tbody', {}, rows.map((cells) => el('tr', {}, cells.map((c, i) =>
      el('td', { class: i === cells.length - 1 ? 'actions' : null }, c))))));
}

// --- wiring ---------------------------------------------------------------------------------------

function isoDate(offsetDays) {
  const d = new Date();
  d.setDate(d.getDate() + offsetDays);
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

document.addEventListener('DOMContentLoaded', () => {
  $('from').value = isoDate(1);
  $('to').value = isoDate(3);

  $('login-form').addEventListener('submit', (e) => {
    e.preventDefault();
    login($('email').value, $('password').value);
  });
  for (const b of document.querySelectorAll('.quick button')) {
    b.addEventListener('click', () => login(b.dataset.email, 'password'));
  }
  $('logout').addEventListener('click', logout);
  $('search-form').addEventListener('submit', (e) => { e.preventDefault(); searchUnits(); });
  $('refresh-mine').addEventListener('click', () => loadMine());
  $('staff-filter').addEventListener('submit', (e) => { e.preventDefault(); loadAll(); });
  $('email-filter').addEventListener('submit', (e) => { e.preventDefault(); loadEmails(); });
  $('replay').addEventListener('click', replay);
  $('forged').addEventListener('click', forgedCall);
});
