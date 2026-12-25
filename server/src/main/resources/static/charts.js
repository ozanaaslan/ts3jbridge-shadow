// One series per chart, one axis, the numbers also as a table.
import {h, svg, pills, clock} from './base.js';

const DAY = new Intl.DateTimeFormat('en-GB', {weekday: 'short', day: 'numeric', month: 'short'});

function ticks(most) {
  if (most <= 0) return [0, 1];
  const raw = most / 4, p = 10 ** Math.floor(Math.log10(raw)), step = Math.max([1, 2, 5, 10].map(n => n * p).find(n => n >= raw), most < 4 ? 1 : 0);
  const all = [];
  for (let i = 0; i <= Math.ceil(most / step - 1e-9); i++) all.push(+(i * step).toFixed(6));
  return all;
}

const short = n => n >= 10000 ? +(n / 1000).toFixed(1) + 'K' : +n.toFixed(2) + '';

/**
 * @param title what is counted
 * @param points [{time, value}]
 * @param options step in ms, line (else columns), text(value) for the tooltip
 */
export function overTime(title, points, options) {
  const box = h('div', {class: 'chart'});
  const {step, line, text} = options, day = step >= 86400000;
  const name = p => day ? DAY.format(p.time) : DAY.format(p.time) + ', ' + clock(p.time) + '–' + clock(p.time + step);
  let table = false;

  function draw() {
    box.replaceChildren();
    const W = Math.max(260, box.clientWidth), H = 190, L = 40, R = 8, T = 10, B = 24;
    const all = ticks(Math.max(...points.map(p => p.value))), most = all.at(-1);
    const band = (W - L - R) / points.length, x = i => L + band * (i + .5), y = v => T + (H - T - B) * (1 - v / most);
    const s = svg('svg', {viewBox: `0 0 ${W} ${H}`, height: H, role: 'img', 'aria-label': title});
    for (const t of all) {
      s.append(svg('line', {class: 'grid-line', x1: L, x2: W - R, y1: y(t), y2: y(t)}));
      const l = svg('text', {x: L - 7, y: y(t) + 4, 'text-anchor': 'end'});
      l.textContent = short(t);
      s.append(l);
    }
    const hours = points.length * step <= 86400000 * 1.5; // names stand at full hours, or where a day begins
    const possible = points.map((p, i) => [new Date(p.time), i]).filter(([d]) => d.getMinutes() === 0 && (hours || d.getHours() === 0)).map(([, i]) => i);
    const every = Math.ceil(possible.length / Math.max(2, Math.floor(W / 85)));
    const named = new Set(possible.filter((_, i) => i % every === 0));
    points.forEach((p, i) => {
      if (!named.has(i) || x(i) > W - 20) return;
      const l = svg('text', {x: x(i), y: H - 6, 'text-anchor': 'middle'});
      l.textContent = hours ? clock(p.time) : new Intl.DateTimeFormat('en-GB', {day: 'numeric', month: 'short'}).format(p.time);
      s.append(l);
    });
    if (line) {
      const path = points.map((p, i) => (i ? 'L' : 'M') + x(i).toFixed(1) + ' ' + y(p.value).toFixed(1)).join('');
      s.append(svg('path', {d: path + `L${x(points.length - 1)} ${y(0)}L${x(0)} ${y(0)}Z`, fill: 'var(--series)', 'fill-opacity': .1}));
      s.append(svg('path', {d: path, fill: 'none', stroke: 'var(--series)', 'stroke-width': 2, 'stroke-linejoin': 'round', 'stroke-linecap': 'round'}));
    } else {
      const w = Math.min(24, Math.max(1.5, band - 2));
      points.forEach((p, i) => {
        if (p.value <= 0) return;
        const top = y(p.value), r = Math.min(4, w / 2, y(0) - top), a = x(i) - w / 2;
        s.append(svg('path', {d: `M${a} ${y(0)}V${top + r}q0 ${-r} ${r} ${-r}h${w - 2 * r}q${r} 0 ${r} ${r}V${y(0)}Z`, fill: 'var(--series)'}));
      });
    }
    const cross = svg('line', {class: 'cross', y1: T, y2: y(0), visibility: 'hidden'}), dot = svg('circle', {r: 4.5, fill: 'var(--series)', stroke: 'var(--card)', 'stroke-width': 2, visibility: 'hidden'});
    s.append(cross, dot);
    const tip = h('div', {class: 'tip', hidden: true});
    let at = -1;
    const show = i => {
      at = Math.max(0, Math.min(points.length - 1, i));
      const p = points[at];
      cross.setAttribute('x1', x(at)); cross.setAttribute('x2', x(at)); cross.setAttribute('visibility', 'visible');
      if (line) { dot.setAttribute('cx', x(at)); dot.setAttribute('cy', y(p.value)); dot.setAttribute('visibility', 'visible'); }
      tip.replaceChildren(h('b', {}, text(p.value)), h('span', {class: 'quiet'}, name(p)));
      tip.hidden = false;
      tip.style.left = Math.max(0, Math.min(W - tip.offsetWidth, x(at) + (x(at) > W * .65 ? -tip.offsetWidth - 10 : 10))) + 'px';
      tip.style.top = '4px';
    };
    const hide = () => { tip.hidden = true; cross.setAttribute('visibility', 'hidden'); dot.setAttribute('visibility', 'hidden'); };
    s.addEventListener('pointermove', e => show(Math.floor(((e.clientX - s.getBoundingClientRect().left) * W / s.clientWidth - L) / band)));
    s.addEventListener('pointerleave', hide);
    s.addEventListener('blur', hide);
    s.setAttribute('tabindex', '0');
    s.addEventListener('keydown', e => { if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') { e.preventDefault(); show(at < 0 ? points.length - 1 : at + (e.key === 'ArrowRight' ? 1 : -1)); } });
    box.append(s, tip);
  }

  const body = h('div', {class: 'body'}, box);
  const tableView = () => h('div', {class: 'scroll'}, h('table', {}, h('tr', {}, h('th', {}, 'Time'), h('th', {class: 'n'}, title)), points.toReversed().map(p => h('tr', {}, h('td', {}, name(p)), h('td', {class: 'n'}, text(p.value))))));
  const how = h('div');
  const change = to => { table = to; how.replaceChildren(pills([[false, 'Chart'], [true, 'Table']], table, change)); body.replaceChildren(table ? tableView() : box); };
  change(false);
  let width = 0;
  new ResizeObserver(() => { if (box.clientWidth && box.clientWidth !== width) { width = box.clientWidth; draw(); } }).observe(box);
  return h('section', {class: 'card'}, h('header', {}, h('h2', {class: 'grow'}, title), how), body);
}

const DAYS = ['Monday', 'Tuesday', 'Wednesday', 'Thursday', 'Friday', 'Saturday', 'Sunday'];

/** How many people are usually here, by day and hour. @param week seven rows of 24 numbers, -1: not known */
export function week(rows) {
  const most = Math.max(0, ...rows.flat()), W = 760, L = 40, cell = (W - L) / 24, HIGH = 22;
  const box = h('div', {class: 'chart'}), tip = h('div', {class: 'tip', hidden: true});
  const s = svg('svg', {viewBox: `0 0 ${W} ${HIGH * 7 + 22}`, role: 'img', 'aria-label': 'People by day and hour'});
  rows.forEach((row, d) => {
    const l = svg('text', {x: L - 8, y: d * HIGH + 15, 'text-anchor': 'end'});
    l.textContent = DAYS[d].slice(0, 3);
    s.append(l);
    row.forEach((v, hour) => {
      const c = svg('rect', {x: L + hour * cell + 1, y: d * HIGH + 1, width: cell - 2, height: HIGH - 2, rx: 3, fill: v <= 0 ? 'var(--c0)' : `var(--c${Math.max(1, Math.min(6, Math.ceil(v / most * 6)))})`});
      c.addEventListener('pointerenter', () => {
        tip.replaceChildren(h('b', {}, v < 0 ? 'Not known yet' : v + (v === 1 ? ' person' : ' people')), h('span', {class: 'quiet'}, `${DAYS[d]}, ${hour}:00–${hour + 1}:00`));
        tip.hidden = false;
        const scale = s.clientWidth / W, x = (L + hour * cell) * scale;
        tip.style.left = Math.max(0, Math.min(s.clientWidth - tip.offsetWidth, x - tip.offsetWidth / 2)) + 'px';
        tip.style.top = (d * HIGH * scale - tip.offsetHeight - 6) + 'px';
      });
      s.append(c);
    });
  });
  for (let hour = 0; hour < 24; hour += 3) {
    const l = svg('text', {x: L + hour * cell + 1, y: HIGH * 7 + 16});
    l.textContent = hour + ':00';
    s.append(l);
  }
  s.addEventListener('pointerleave', () => { tip.hidden = true; });
  box.append(s, tip);
  const legend = h('span', {class: 'row small quiet'}, '0', svgKey(), short(most));
  return h('section', {class: 'card'}, h('header', {}, h('h2', {class: 'grow'}, 'People usually here, last four weeks'), legend), h('div', {class: 'body'}, box));
}

function svgKey() {
  const s = svg('svg', {width: 7 * 14, height: 10});
  for (let i = 0; i < 7; i++) s.append(svg('rect', {x: i * 14, width: 13, height: 10, rx: 2, fill: `var(--c${i})`}));
  return s;
}
