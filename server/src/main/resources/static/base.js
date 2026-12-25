// The small things everything else is made of. Texts from people only ever become text, never HTML.

export function h(tag, props, ...children) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v === undefined || v === null || v === false) continue;
    if (k.startsWith('on')) e.addEventListener(k.slice(2), v);
    else if (k === 'tint') e.style.setProperty('--tint', v);
    else if (k === 'value' || k === 'checked' || k === 'disabled') e[k] = v;
    else e.setAttribute(k, v === true ? '' : v);
  }
  add(e, children);
  return e;
}

function add(e, children) {
  for (const c of children) {
    if (Array.isArray(c)) add(e, c);
    else if (c !== null && c !== undefined && c !== false) e.append(c);
  }
}

const PATHS = {
  overview: 'M4 5h7v6H4zM13 5h7v4h-7zM13 11h7v8h-7zM4 13h7v6H4z',
  people: 'M9 11a3.500 3.500 0 1 0 0-7 3.500 3.500 0 0 0 0 7zM2.500 20c0-4 2.500-6.500 6.500-6.500s6.500 2.500 6.500 6.500zM16 11.500a3 3 0 1 0-1.500-5.600M17.500 20h4c0-3.500-1.700-5.500-4.500-6',
  reports: 'M5 21V4M5 4h11l-2 4 2 4H5',
  bans: 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18zM5.700 5.700l12.600 12.600',
  log: 'M6 3h9l4 4v14H6zM9 11h7M9 15h7',
  groups: 'M12 3l8 2.800v5.700c0 4.800-3.300 8-8 9.500-4.700-1.500-8-4.700-8-9.500V5.800z',
  channels: 'M4 5h16v10H11l-4 4v-4H4z',
  bots: 'M5 9h14v10H5zM12 9V5M12 4.500h.01M9 13.500h.01M15 13.500h.01M2.500 13v3M21.500 13v3',
  rules: 'M13 3L5 14h6l-1 7 9-12h-7z',
  stats: 'M4 20h16M7 17v-6M12 17V5M17 17v-9',
  server: 'M4 4h16v6H4zM4 14h16v6H4zM7.500 7h.01M7.500 17h.01',
  sounds: 'M4 9.500v5h3.500L12 18.500v-13L7.500 9.500zM15.500 9a4.200 4.200 0 0 1 0 6M18 6.500a7.800 7.800 0 0 1 0 11',
  more: 'M5 12h.01M12 12h.01M19 12h.01', close: 'M6 6l12 12M18 6L6 18', yes: 'M4 12.500l5.500 5.500L20 7', none: 'M5 12h14', plus: 'M12 5v14M5 12h14',
  up: 'M6 14l6-6 6 6', down: 'M6 10l6 6 6-6', copy: 'M9 9h11v11H9zM5 15H4V4h11v1', grip: 'M9 6h.01M15 6h.01M9 12h.01M15 12h.01M9 18h.01M15 18h.01',
  out: 'M14 4h5v16h-5M10 8l-4 4 4 4M6 12h9', back: 'M14 6l-6 6 6 6', play: 'M8 5l11 7-11 7z', person: 'M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM4.500 21c0-4.500 3-7 7.500-7s7.500 2.500 7.500 7',
};

export function icon(name) {
  const s = svg('svg', {viewBox: '0 0 24 24', fill: 'none', stroke: 'currentColor', 'stroke-width': ['more', 'grip'].includes(name) ? 3 : 1.8, 'stroke-linecap': 'round', 'stroke-linejoin': 'round', 'aria-hidden': 'true'});
  s.append(svg('path', {d: PATHS[name]}));
  return s;
}

export function svg(tag, props) {
  const e = document.createElementNS('http://www.w3.org/2000/svg', tag);
  for (const [k, v] of Object.entries(props || {})) e.setAttribute(k, v);
  return e;
}

// ---- the server

export class Problem extends Error {
  constructor(status, text) { super(text); this.status = status; }
}

export async function api(path, body) {
  let r;
  try {
    r = await fetch('api/' + path, body === undefined ? {} : {method: 'POST', headers: {'X-Shadow': '1', 'Content-Type': 'application/json'}, body: JSON.stringify(body)});
  } catch (e) {
    throw new Problem(0, 'The server cannot be reached.');
  }
  const m = await r.json().catch(() => ({}));
  if (!r.ok) throw new Problem(r.status, m.problem || 'The server had a problem (' + r.status + ').');
  return m;
}

/** Does one thing on the server. @return the answers, or null if it was refused; then the reason is shown */
export async function act(message, good) {
  try {
    const {said} = await api('act', message);
    const bad = said.find(m => m.t === 'event' && m.tone === 'bad');
    said.filter(m => m.t === 'event').forEach(m => toast(m.text, m.tone));
    if (bad) return null;
    if (good && !said.some(m => m.t === 'event')) toast(good, 'good');
    document.dispatchEvent(new Event('changed'));
    return said;
  } catch (e) {
    failed(e);
    return null;
  }
}

export function failed(e) {
  if (e.status === 401) document.dispatchEvent(new Event('out'));
  else toast(e.message, 'bad');
}

let toasts;
export function toast(text, tone) {
  if (!toasts?.isConnected) document.body.append(toasts = h('div', {class: 'toasts', role: 'status'}));
  const t = h('div', {class: 'toast ' + (tone || '')}, text);
  toasts.append(t);
  setTimeout(() => t.remove(), tone === 'bad' ? 8000 : text.includes('key') ? 60000 : 4500);
}

// ---- controls

export const button = (text, onclick, kind, more) => h('button', {type: 'button', class: 'button ' + (kind || ''), onclick, ...more}, text);
export const field = (label, control) => h('label', {class: 'field'}, h('span', {}, label), control);
export const toggle = (label, checked, onchange, more) => h('label', {class: 'toggle'}, h('input', {type: 'checkbox', checked, onchange: e => onchange?.(e.target.checked, e.target), ...more}), h('span', {}, label));
export const card = (title, body, ...more) => h('section', {class: 'card'}, title && h('header', {}, h('h2', {class: 'grow'}, title), more), body);
export const empty = text => h('div', {class: 'empty'}, text);

export function choice(options, value, onchange, more) {
  const s = h('select', {onchange: e => onchange?.(e.target.value), ...more}, options.map(([v, text]) => h('option', {value: v}, text)));
  s.value = String(value);
  return s;
}

export function pills(options, value, onchange) {
  return h('div', {class: 'pills', role: 'group'}, options.map(([v, text]) => h('button', {type: 'button', class: v === value ? 'here' : '', 'aria-pressed': String(v === value), onclick: () => onchange(v)}, text)));
}

/**
 * Asks for something in a window. Fields: [name, label, value, kind], with kind text, tall, password, number, check or a list for a choice.
 * @return the answers by name, or null
 */
export function ask(title, more, fields, yes, danger) {
  return new Promise(done => {
    const controls = {};
    const made = (fields || []).map(([name, label, value, kind]) => {
      if (kind === 'check') {
        const t = toggle(label, !!value);
        controls[name] = () => t.firstChild.checked;
        return t;
      }
      const c = Array.isArray(kind) ? choice(kind, value) : kind === 'tall' ? h('textarea', {rows: 6, value: value ?? ''}) : h('input', {type: kind || 'text', value: value ?? '', autocomplete: 'off'});
      controls[name] = () => kind === 'number' ? Number(c.value) || 0 : c.value;
      return field(label, c);
    });
    let answer = null;
    const d = h('dialog', {onclose: () => { d.remove(); done(answer); }},
      h('form', {method: 'dialog', onsubmit: e => { e.preventDefault(); answer = Object.fromEntries(Object.entries(controls).map(([k, f]) => [k, f()])); d.close(); }},
        h('div', {}, h('h2', {}, title), more && h('p', {class: 'quiet'}, more)),
        made.length > 0 && h('div', {class: 'card'}, made),
        h('div', {class: 'row end'}, button('Cancel', () => d.close()), h('button', {class: 'button main ' + (danger ? 'danger' : '')}, yes || 'OK'))));
    document.body.append(d);
    d.showModal();
  });
}

let menu;
export function openMenu(at, entries) {
  menu?.remove();
  const m = menu = h('div', {class: 'menu', role: 'menu'}, entries.filter(Boolean).map(e => e === '-' ? h('hr') : h('button', {type: 'button', role: 'menuitem', class: e[2] || '', onclick: () => { m.remove(); e[1](); }}, e[0])));
  document.body.append(m);
  const r = at.getBoundingClientRect();
  m.style.left = Math.max(8, Math.min(r.left, innerWidth - m.offsetWidth - 8)) + 'px';
  m.style.top = Math.max(8, r.bottom + m.offsetHeight + 8 > innerHeight ? r.top - m.offsetHeight - 4 : r.bottom + 4) + 'px';
  m.querySelector('button')?.focus();
  const away = e => { if (e.type === 'keydown' ? e.key === 'Escape' : !m.contains(e.target)) { m.remove(); removeEventListener('mousedown', away, true); removeEventListener('keydown', away, true); at.focus?.(); } };
  addEventListener('mousedown', away, true);
  addEventListener('keydown', away, true);
  m.addEventListener('keydown', e => {
    const all = [...m.querySelectorAll('button')];
    const i = all.indexOf(document.activeElement) + (e.key === 'ArrowDown' ? 1 : e.key === 'ArrowUp' ? -1 : 0);
    if (e.key.startsWith('Arrow')) { e.preventDefault(); all[(i + all.length) % all.length].focus(); }
  });
}

// ---- looks

const COLORS = ['#3b82d6', '#2f9e6e', '#8b62d9', '#d2577a', '#1c9aa8', '#c26a35', '#5a6fd8'];
export function tint(text) {
  let n = 0;
  for (const c of String(text)) n = (n * 31 + c.charCodeAt(0)) >>> 0;
  return COLORS[n % COLORS.length];
}

export function face(p, size) {
  return h('span', {class: 'badge ' + (size || ''), tint: tint(p.member), 'aria-hidden': 'true'}, p.avatar ? h('img', {src: 'avatars/' + p.avatar, alt: ''}) : [...(p.name || '?')][0].toUpperCase());
}

export function groupTint(state, g) {
  return g.everybody ? '#7d8590' : !g.channel && state.groups.every(x => x.channel || x.rank <= g.rank) ? '#d9942b' : COLORS[state.groups.map(x => x.id).sort((a, b) => a - b).indexOf(g.id) % COLORS.length];
}

export function crest(state, g, size) {
  return h('span', {class: 'badge ' + (size || ''), tint: groupTint(state, g), 'aria-hidden': 'true'}, g.icon ? h('img', {class: 'icon', src: 'avatars/' + g.icon, alt: ''}) : [...(g.name || '?')][0].toUpperCase());
}

export const chip = (state, g, more) => h('span', {class: 'chip', tint: groupTint(state, g)}, g.icon && h('img', {src: 'avatars/' + g.icon, alt: ''}), g.name + (more || ''));

const DATE = new Intl.DateTimeFormat('en-GB', {day: 'numeric', month: 'short', year: 'numeric'}), CLOCK = new Intl.DateTimeFormat('en-GB', {hour: '2-digit', minute: '2-digit'});
export const clock = t => CLOCK.format(t);
export function when(t) {
  if (!t) return 'never';
  const ago = (Date.now() - t) / 1000;
  if (ago > -5 && ago < 60) return 'just now';
  if (ago >= 60 && ago < 3600) return Math.floor(ago / 60) + ' min ago';
  return (new Date(t).toDateString() === new Date().toDateString() ? 'today' : DATE.format(t)) + ', ' + clock(t);
}
export function long(seconds) {
  if (seconds < 60) return Math.round(seconds) + ' s';
  const m = Math.floor(seconds / 60), hours = Math.floor(m / 60);
  return m < 60 ? m + ' min' : hours < 48 ? hours + ' h ' + m % 60 + ' min' : Math.floor(hours / 24) + ' days ' + hours % 24 + ' h';
}
export const number = n => Number(n).toLocaleString('en-US');
