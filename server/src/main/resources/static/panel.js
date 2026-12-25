import {h, icon, api, act, failed, button, field, toggle, card, empty, choice, pills, ask, openMenu, toast, face, crest, chip, tint, when, long, number, Problem} from './base.js';
import {overTime, week} from './charts.js';
import {rulesPage} from './rules.js';

let state = null, text = '', main, side, drawn = 0;
const may = n => state.may.includes(n);
const anywhere = (n, c) => (c?.may || state.may).includes(n);

// ---- logging in

function login(problem) {
  state = null;
  text = '';
  const say = h('p', {class: 'quiet', role: 'status'}, problem || '');
  const box = h('div', {class: 'card column'}, h('div', {class: 'row'}, h('img', {src: 'icon.svg', alt: '', width: 40, height: 40}), h('div', {}, h('h1', {}, 'Web panel'), h('div', {class: 'quiet'}, location.host))));
  const first = h('div', {class: 'column'},
    h('ol', {}, h('li', {}, 'Be on this Shadow server with TeamSpeak, on the same internet connection.'), h('li', {}, 'Get a code. It appears in TeamSpeak.'), h('li', {}, 'Type it here.')),
    button('Get a code', async e => {
      const b = e.currentTarget;
      b.disabled = true;
      try { await api('login', {}); second(); } catch (x) { say.textContent = x.message; }
      b.disabled = false;
    }, 'main'));
  const part = h('div', {}, first);
  function second() {
    say.textContent = 'If you are on the server and may use the panel, the code is in TeamSpeak now. It is valid for five minutes.';
    const code = h('input', {'aria-label': 'Code', placeholder: 'XXXX-XXXX', maxlength: 9, autocomplete: 'one-time-code', spellcheck: 'false'});
    code.addEventListener('input', () => { const c = code.value.toUpperCase().replace(/[^A-Z0-9]/g, ''); code.value = c.length > 4 ? c.slice(0, 4) + '-' + c.slice(4, 8) : c; });
    part.replaceChildren(h('form', {class: 'column', onsubmit: async e => {
      e.preventDefault();
      try { await api('code', {code: code.value}); start(); } catch (x) { say.textContent = x.message; code.select(); if (x.status === 410) part.replaceChildren(first); }
    }}, code, h('div', {class: 'row'}, button('Back', () => { say.textContent = ''; part.replaceChildren(first); }), h('button', {class: 'button main grow'}, 'Log in'))));
    code.focus();
  }
  box.append(part, say);
  document.title = 'Web panel';
  document.body.replaceChildren(h('div', {class: 'login'}, box));
}
document.addEventListener('out', () => { if (state) login('You were logged out. Log in again.'); });

// ---- the frame

const PAGES = [
  ['overview', 'Overview', () => true, overview], ['people', 'People', () => may('group.give') || may('group.edit') || state.groups.some(g => g.give), people], ['channels', 'Channels', () => true, channels],
  ['sounds', 'Sounds', () => may('sounds.edit'), sounds], ['reports', 'Reports', () => may('member.reports'), reports], ['bans', 'Bans', () => may('member.ban'), bans], ['groups', 'Permissions', () => may('group.edit') || may('group.give'), groups],
  ['rules', 'Automations', () => may('rules.edit'), rules], ['bots', 'Bots', () => may('bot.edit'), bots], ['stats', 'Statistics', () => may('web.stats'), stats], ['log', 'Log', () => may('server.log'), log],
  ['server', 'Server', () => may('server.edit') || may('server.slots'), server]];
const LIVE = ['overview', 'channels', 'sounds', 'bans', 'groups'];

async function start() {
  try {
    await look();
  } catch (e) {
    return login(e.status === 401 ? '' : e.message);
  }
  side = h('nav', {class: 'side', 'aria-label': 'Pages'});
  main = h('main');
  document.body.replaceChildren(h('div', {class: 'app'}, side, main));
  draw();
}

async function look() {
  const r = await fetch('api/state');
  const t = await r.text();
  if (!r.ok) throw new Problem(r.status, r.status === 401 ? '' : 'The server had a problem.');
  if (t === text) return false;
  text = t;
  state = JSON.parse(t);
  return true;
}

const route = () => location.hash.replace(/^#\//, '').split('/').map(decodeURIComponent);

function frame(page) {
  const me = state.people.find(p => p.member === state.me) || {member: state.me, name: state.myName};
  side.replaceChildren(h('div', {class: 'brand'}, h('img', {src: 'icon.svg', alt: ''}), h('div', {class: 'grow'}, h('div', {class: 'strong cut'}, state.name), h('div', {class: 'quiet small'}, state.people.length + (state.slots ? ' of ' + state.slots : '') + ' here'))),
    ...PAGES.filter(p => p[2]()).map(([id, name]) => h('a', {href: '#/' + id, class: id === page ? 'here' : '', 'aria-current': id === page ? 'page' : null, title: name}, icon(id), h('span', {}, name), id === 'reports' && state.openReports > 0 && h('b', {class: 'count'}, state.openReports))),
    h('div', {class: 'foot'}, face(me), h('div', {class: 'grow'}, h('div', {class: 'strong cut'}, state.myName), h('div', {class: 'quiet small'}, state.groups.filter(g => me.groups?.includes(g.id)).map(g => g.name)[0] || '')),
      button(icon('out'), async () => { await api('logout', {}).catch(() => {}); login(''); }, 'plain', {title: 'Log out', 'aria-label': 'Log out'})));
}

async function draw() {
  if (!state) return;
  const [id, ...rest] = route();
  const page = PAGES.find(p => p[0] === id && p[2]()) || PAGES[0];
  frame(page[0]);
  document.title = page[1] + ' – ' + state.name;
  const at = scrollY, turn = ++drawn, same = main.dataset.at === location.hash;
  const header = h('header', {}, h('h1', {class: 'grow'}, page[1])), fresh = h('main', {'data-at': location.hash}, header);
  await page[3](fresh, header, ...rest);
  if (turn !== drawn) return;
  main.replaceWith(fresh);
  main = fresh;
  scrollTo(0, same ? at : 0);
}
addEventListener('hashchange', draw);
document.addEventListener('changed', () => setTimeout(tick, 250));

let busy = false;
async function tick() {
  if (!state || busy || document.hidden) return;
  busy = true;
  try {
    if (await look()) {
      const page = route()[0] || 'overview';
      const writing = document.querySelector('dialog, .menu') || main.contains(document.activeElement) && document.activeElement.matches('input:not([type=checkbox]), textarea, select');
      if (LIVE.includes(page) && !writing) await draw(); else frame(page);
    }
  } catch (e) {
    if (e.status === 401) document.dispatchEvent(new Event('out'));
  }
  busy = false;
}
setInterval(tick, 3000);

// ---- people

const space = id => state.channels.find(c => c.id === id);

const TIMES = [[0, 'for ever'], [10, '10 minutes'], [60, 'an hour'], [1440, 'a day'], [10080, 'a week'], [43200, '30 days']];

async function warn(p) { const a = await ask('Warn ' + p.name, 'It is kept in the log. Who is not here gets it later.', [['text', 'What for', '']], 'Warn', true); if (a) return act({t: 'warn', member: p.member, text: a.text}); }
async function ban(p) { const a = await ask('Ban ' + p.name, null, [['reason', 'Reason (may stay empty)', ''], ['minutes', 'How long', 1440, TIMES]], 'Ban', true); if (a) return act({t: 'ban', member: p.member, reason: a.reason, minutes: +a.minutes}, 'Banned'); }

/** What can be done with somebody who is here. */
function personMenu(at, p) {
  const c = space(p.channel);
  openMenu(at, [
    ['Details', () => { location.hash = '#/people/' + p.member; }],
    may('chat.private') && ['Message…', async () => { const a = await ask('Message to ' + p.name, 'It appears in their chat on the server.', [['text', 'Message', '', 'tall']], 'Send'); if (a?.text) act({t: 'say', to: 'person', who: p.id, text: a.text}, 'Sent'); }],
    may('chat.poke') && ['Poke…', async () => { const a = await ask('Poke ' + p.name, null, [['text', 'Message', '']], 'Poke'); if (a) act({t: 'poke', who: p.id, text: a.text}, 'Poked'); }],
    anywhere('member.move', c) && ['Move…', async () => { const a = await ask('Move ' + p.name, null, [['channel', 'To', p.channel, state.channels.map(x => [x.id, x.name])]], 'Move'); if (a) act({t: 'move', who: p.id, channel: +a.channel}, 'Moved'); }],
    c?.moderated && anywhere('voice.talkpower', c) && [p.talk ? 'Take talk power' : 'Let them talk', () => act({t: 'talk', who: p.id, on: !p.talk})],
    '-',
    may('member.warn') && ['Warn…', () => warn(p), 'danger'],
    anywhere('member.kick.channel', c) && !c?.main && ['Kick from the channel…', async () => { const a = await ask('Kick ' + p.name + ' from the channel?', null, [['reason', 'Reason (may stay empty)', '']], 'Kick', true); if (a) act({t: 'channelKick', who: p.id, reason: a.reason}, 'Kicked'); }, 'danger'],
    may('member.kick.server') && ['Kick from the server…', async () => { const a = await ask('Kick ' + p.name + ' from the server?', null, [['reason', 'Reason (may stay empty)', '']], 'Kick', true); if (a) act({t: 'kick', who: p.id, reason: a.reason}, 'Kicked'); }, 'danger'],
    may('member.ban') && ['Ban…', () => ban(p), 'danger']]);
}

function tree(all, line) {
  const out = [];
  const walk = (parent, depth) => all.filter(c => c.parent === parent).forEach(c => { out.push(line(c, depth)); walk(c.id, depth + 1); });
  walk(0, 0);
  return out;
}

const indent = (e, depth, more) => { e.style.paddingLeft = 16 + depth * 20 + (more || 0) + 'px'; return e; };

async function overview(main, header) {
  let day = null;
  if (may('web.stats')) try { day = await api('stats?days=1'); } catch (e) { return failed(e); }
  const sum = i => day.rows.reduce((a, r) => a + r[i], 0);
  if (may('chat.server')) header.append(button('Message to everybody', async () => { const a = await ask('Message to everybody', 'Everybody on the server can read this.', [['text', 'Message', '', 'tall']], 'Send'); if (a?.text) act({t: 'say', to: 'server', text: a.text}, 'Sent'); }));
  const tile = (label, value, more) => h('div', {class: 'card tile'}, h('span', {class: 'quiet'}, label), h('b', {}, value, more && h('small', {}, more)));
  const here = card('Here now', h('div', {class: 'lines'}, tree(state.channels, (c, depth) => [
    indent(h('div', {class: 'channel'}, sign(c), h('span', {class: 'grow cut'}, title(c)), c.hidden && h('span', {class: 'tag'}, 'people hidden'), c.text && h('span', {class: 'tag'}, 'text'), c.locked && h('span', {class: 'tag'}, 'password'), c.moderated && h('span', {class: 'tag'}, 'moderated'), h('span', {class: 'quiet small numbers'}, state.people.filter(p => p.channel === c.id).length || '')), depth),
    ...state.people.filter(p => p.channel === c.id).map(p => indent(h('div', {}, face(p, 'tiny'), h('a', {href: '#/people/' + p.member, class: 'cut'}, p.name), h('span', {class: 'row wrap grow'}, groupsOf(p.groups).map(g => chip(state, g))),
      p.away && h('span', {class: 'tag', title: p.awayText}, 'away'), p.muted && h('span', {class: 'tag'}, 'muted'), p.asks && h('span', {class: 'tag warn'}, 'would like to talk'),
      button(icon('more'), e => personMenu(e.currentTarget, p), 'plain', {'aria-label': 'What to do with ' + p.name})), depth, 14))])));
  main.append(h('div', {class: 'column'},
    h('div', {class: 'grid tiles'}, tile('People here', state.people.length, state.slots ? ' of ' + state.slots : ''), day && tile('Messages, 24 hours', number(sum(1))), day && tile('Talked, 24 hours', long(sum(3))), day && tile('Visits, 24 hours', number(sum(5))),
      may('member.reports') && tile('Open reports', state.openReports)),
    h('div', {class: 'grid main-side'}, here, h('div', {class: 'column'},
      may('member.reports') && state.openReports > 0 && await openReports(),
      day && overTime('People, last 24 hours', day.rows.map((r, i) => ({time: day.first + i * day.step, value: r[0]})), {step: day.step, line: true, text: v => v + (v === 1 ? ' person' : ' people')})))));
}

const sign = c => c.icon && h('img', {src: 'avatars/' + c.icon, alt: '', width: 16, height: 16});
/** Without what only tells the client how a spacer looks. */
const title = c => (c.parent ? '' : c.name.replace(/^\[[*lcr]?spacer[^\]]*\]/, '').trim()) || c.name;
const groupsOf = ids => state.groups.filter(g => ids?.includes(g.id));

async function openReports() {
  try {
    const {entries} = await api('log?kind=report&open=true');
    return card('Open reports', h('div', {class: 'lines'}, entries.slice(0, 5).map(report)), h('a', {href: '#/reports'}, 'All'));
  } catch (e) { return null; }
}

function report(r) {
  const who = {member: r.target, name: r.targetName};
  return h('div', {}, face(who), h('div', {class: 'grow'}, h('div', {}, h('a', {href: '#/people/' + r.target, class: 'strong'}, r.targetName)), h('div', {}, r.text), h('div', {class: 'quiet small'}, 'by ' + r.actorName + ', ' + when(r.time))),
    r.open ? button('Close', () => mark(r, false)) : h('span', {class: 'tag good'}, 'closed'),
    button(icon('more'), e => openMenu(e.currentTarget, [may('member.warn') && ['Warn…', () => warn(who)], may('member.ban') && ['Ban…', () => ban(who), 'danger'], '-', r.open ? ['Close', () => mark(r, false)] : ['Open again', () => mark(r, true)]]), 'plain', {'aria-label': 'More'}));
}

async function mark(r, open) {
  try { await api('reports/' + r.id, {open}); toast(open ? 'Opened again' : 'Closed', 'good'); await look(); draw(); } catch (e) { failed(e); }
}

async function reports(main, header, which) {
  header.append(pills([['open', 'Open'], ['all', 'All']], which || 'open', v => { location.hash = '#/reports/' + v; }));
  main.append(await pages('log?kind=report&open=' + (which !== 'all'), report, which === 'all' ? 'Nobody was reported yet.' : 'No open reports.'));
}

/** Fifty at a time. */
async function pages(path, line, nothing) {
  const lines = h('div', {class: 'lines'}), box = card(null, lines);
  let page = 0;
  const more = async () => {
    try {
      const m = await api(path + '&page=' + page++);
      lines.querySelector('.further')?.remove();
      lines.append(...m.entries.map(line));
      if (m.more) lines.append(h('div', {class: 'further'}, button('Show older ones', more)));
      if (!lines.children.length) lines.append(empty(nothing));
    } catch (e) { failed(e); }
  };
  await more();
  return box;
}

const KINDS = {join: ['connected', ''], leave: ['left', ''], report: ['reported', 'warn'], warning: ['warned', 'warn'], kick: ['kicked', 'bad'], ban: ['banned', 'bad'], unban: ['unbanned', 'good'], group: ['groups', 'info'], permission: ['permissions', 'info'],
  channel: ['channel', ''], bot: ['bot', 'info'], server: ['server', 'info'], rule: ['automation', 'info'], web: ['web panel', ''], closed: ['report', 'good']};

const entry = e => h('div', {}, h('span', {class: 'quiet small numbers'}, when(e.time)), h('span', {class: 'tag ' + (KINDS[e.kind]?.[1] || '')}, KINDS[e.kind]?.[0] || e.kind),
  h('span', {class: 'grow'}, e.actorName && h('span', {class: 'strong'}, e.actorName), e.actorName && e.targetName && ' → ', e.targetName && h('a', {href: '#/people/' + e.target}, e.targetName), (e.actorName || e.targetName) && e.text && ': ', e.text));

async function log(main, header, kind) {
  header.append(h('div', {}, choice([['', 'Everything'], ['join', 'Connected'], ['leave', 'Left'], ['warning', 'Warnings'], ['kick', 'Kicks'], ['ban', 'Bans'], ['group', 'Groups'], ['permission', 'Permissions'], ['channel', 'Channels'], ['server', 'Server'], ['rule', 'Automations'], ['bot', 'Bots'], ['web', 'Web panel']], kind || '', v => { location.hash = '#/log/' + v; }, {'aria-label': 'Show'})));
  main.append(await pages('log?kind=' + encodeURIComponent(kind || ''), entry, 'Nothing happened yet.'));
}

function bans(main) {
  main.append(card(null, state.bans?.length ? h('div', {class: 'lines'}, state.bans.map(b => h('div', {}, face(b), h('div', {class: 'grow'}, h('a', {href: '#/people/' + b.member, class: 'strong'}, b.name), h('div', {class: 'quiet'}, b.reason || 'No reason given')),
    h('span', {class: 'tag ' + (b.until ? 'warn' : 'bad')}, b.until ? 'until ' + when(b.until) : 'for ever'), button('Unban', () => act({t: 'unban', member: b.member}, 'Unbanned'))))) : empty('Nobody is banned.')),
    h('p', {class: 'quiet small'}, 'A ban counts for the key of the person and their TeamSpeak identity. You can ban somebody on their page, also while they are not here.'));
}

let search = '';
async function people(main, header, id) {
  const list = h('div'), detail = h('div', {class: 'column'});
  const input = h('input', {type: 'search', placeholder: 'Search people', value: search, 'aria-label': 'Search people', oninput: e => { search = e.target.value; clearTimeout(input.timer); input.timer = setTimeout(find, 250); }});
  async function find() {
    const m = (await act({t: 'members', search}))?.find(x => x.t === 'members');
    if (m) list.replaceChildren(...m.members.map(p => h('button', {type: 'button', class: 'pick' + (p.member === id ? ' here' : ''), onclick: () => { location.hash = '#/people/' + p.member; }}, face(p), h('span', {class: 'grow'}, h('div', {class: 'strong cut'}, p.name), h('div', {class: 'quiet small'}, p.bot ? 'bot' : p.here ? 'here' : when(p.seen))))), ...(m.members.length ? [] : [empty('Nobody found.')]));
  }
  main.append(h('div', {class: 'grid list-detail'}, h('div', {class: 'column'}, input, list), detail));
  await find();
  if (!id) return detail.append(empty('Choose somebody on the left.'));
  let p;
  try { p = await api('people/' + encodeURIComponent(id)); } catch (e) { return failed(e); }
  const there = state.people.find(x => x.member === id);
  const banned = state.bans?.some(b => b.member === id);
  const fact = (name, value) => value !== undefined && value !== '' && value !== null && [h('dt', {}, name), h('dd', {}, value)];
  const mine = state.groups.filter(g => p.until[g.id] !== undefined);
  const again = async m => { if (await act(m)) draw(); };
  detail.append(h('div', {class: 'card'}, h('div', {class: 'body row wrap'}, face(p, 'large'), h('div', {class: 'grow'}, h('h1', {}, p.name), h('div', {class: 'quiet'}, there ? 'Here, in ' + p.channelName : 'Last seen ' + when(p.seen))),
    banned && h('span', {class: 'tag bad'}, 'banned'), there && button('Do something', e => personMenu(e.currentTarget, there)), may('member.warn') && button('Warn', async () => { if (await warn(p)) draw(); }),
    may('member.ban') && (banned ? button('Unban', () => again({t: 'unban', member: id})) : id !== state.me && button('Ban', async () => { if (await ban(p)) setTimeout(draw, 400); })))),
    h('div', {class: 'grid two'},
      card('About', h('div', {class: 'body'}, h('dl', {class: 'facts'}, fact('First visit', when(p.first)), fact('Visits', number(p.visits)), fact('Time here', long(p.allOnline)), fact('Talked', long(p.voice)), fact('Messages', number(p.messages)),
        fact('Warnings', number(p.warnings)), fact('Reports', number(p.reports)), fact('Client', p.client && p.client + ' on ' + p.platform), fact('Ping', p.ping >= 0 ? p.ping + ' ms' : ''), fact('Address', p.address), fact('Idle', there && long(p.idle)),
        fact('TeamSpeak', p.teamSpeak && p.teamSpeak + (p.confirmed ? ' (confirmed)' : '')), fact('Description', p.about)))),
      card('Groups', h('div', {class: 'lines'}, mine.map(g => h('div', {}, crest(state, g, 'tiny'), h('span', {class: 'grow'}, g.name, p.until[g.id] > 0 && h('span', {class: 'quiet small'}, ' until ' + when(p.until[g.id]))), g.give && button(icon('close'), () => again({t: 'group', member: id, group: g.id, on: false}), 'plain', {title: 'Take', 'aria-label': 'Take ' + g.name}))), !mine.length && empty('Only what everybody has')),
        state.groups.some(g => g.give && !mine.includes(g)) && button([icon('plus'), 'Give'], async () => { const a = await ask('Give a group to ' + p.name, null, [['group', 'Group', state.groups.find(g => g.give && !mine.includes(g)).id, state.groups.filter(g => g.give && !mine.includes(g)).map(g => [g.id, g.name])], ['minutes', 'How long', 0, TIMES]], 'Give'); if (a) again({t: 'group', member: id, group: +a.group, on: true, minutes: +a.minutes}); }))));
  if (may('group.edit') || may('group.give')) detail.append(h('details', {}, h('summary', {class: 'strong'}, 'Permissions only for ' + p.name), h('div', {class: 'column'}, await nodes({member: id}))));
  if (may('server.log')) detail.append(h('h2', {}, 'What happened'), await pages('log?who=' + encodeURIComponent(id), entry, 'Nothing yet.'));
}

// ---- channels

function channels(main, header) {
  const create = may('channel.create.permanent');
  if (create) header.append(button([icon('plus'), 'New channel'], () => editChannel(null, 0), 'main'));
  main.append(card(null, h('div', {class: 'lines'}, tree(state.channels, (c, depth) => indent(h('div', {}, sign(c), h('div', {class: 'grow'}, h('span', {class: 'strong'}, title(c)), h('div', {class: 'quiet small cut'}, c.topic)), c.main && h('span', {class: 'tag info'}, 'default'), c.temporary && h('span', {class: 'tag'}, 'temporary'), c.text && h('span', {class: 'tag'}, 'text'), c.locked && h('span', {class: 'tag'}, 'password'), c.moderated && h('span', {class: 'tag'}, 'moderated'), ...ranked(c),
    c.owner && h('span', {class: 'quiet small'}, 'of ' + c.owner), h('span', {class: 'quiet small numbers'}, state.people.filter(p => p.channel === c.id).length + (c.limit ? '/' + c.limit : '')),
    (anywhere('channel.edit', c) || anywhere('channel.delete', c) || c.text && anywhere('channel.clear', c)) && button(icon('more'), e => openMenu(e.currentTarget, [
      anywhere('channel.edit', c) && ['Edit…', () => editChannel(c)], create && ['New channel below…', () => editChannel(null, c.id)],
      may('channel.edit') && neighbour(c, -1) && ['Up', () => act({t: 'channelPlace', channel: c.id, after: neighbour(c, -2)?.id || 0, parent: c.parent})],
      may('channel.edit') && neighbour(c, 1) && ['Down', () => act({t: 'channelPlace', channel: c.id, after: neighbour(c, 1).id})], '-',
      c.text && anywhere('channel.clear', c) && ['Clear log…', async () => { if (await ask('Clear the log of "' + c.name + '"?', 'Everything written there is deleted for everybody.', [], 'Clear', true)) act({t: 'clear', channel: c.id}, 'Cleared'); }, 'danger'],
      anywhere('channel.delete', c) && !c.main && ['Delete…', async () => { if (await ask('Delete the channel "' + c.name + '"?', 'Those below it go too, and the people in them into the default channel.', [], 'Delete', true)) act({t: 'channelDelete', channel: c.id}, 'Deleted'); }, 'danger']]), 'plain', {'aria-label': 'What to do with ' + c.name})), depth)))));
}

function sounds(main) {
  main.append(card('Sounds for everybody', h('div', {class: 'lines'}, state.sounds.map(s => h('div', {}, h('div', {class: 'grow'}, h('span', {class: 'strong'}, s.name), h('div', {class: 'quiet small'}, (s.milliseconds / 1000).toFixed(1) + ' s' + (s.by ? ', from ' + s.by : ''))),
    button(icon('more'), e => openMenu(e.currentTarget, [
      ['Rename…', async () => { const a = await ask('Rename "' + s.name + '"', null, [['name', 'Name', s.name]], 'Save'); if (a) act({t: 'soundEdit', id: s.id, name: a.name}, 'Saved'); }],
      ['Delete…', async () => { if (await ask('Delete the sound "' + s.name + '"?', 'Nobody can play it any more.', [], 'Delete', true)) act({t: 'soundDelete', id: s.id}, 'Deleted'); }, 'danger']]), 'plain', {'aria-label': 'What to do with ' + s.name})))),
    !state.sounds.length && empty('No sounds yet'), h('div', {class: 'body quiet small'}, state.mostSounds ? 'Up to ' + state.mostSounds + '. Add them in TeamSpeak with the module Soundboard.' : 'The soundboard is off on this server.')));
}

function neighbour(c, by) {
  const all = state.channels.filter(x => x.parent === c.parent);
  return all[all.indexOf(c) + by];
}

const RANKS = [['rankJoin', 'enter'], ['rankLook', 'see who is in it'], ['rankRead', 'read the description'], ['rankTalk', 'talk']];
const ranked = c => RANKS.filter(([k]) => c[k]).map(([k, text]) => h('span', {class: 'tag', title: 'Needed rank to ' + text}, text.split(' ')[0] + ' ' + c[k] + '+'));

/** The password encrypts the channel, so the server only gets a word made of it, see ChannelKey in the client. */
async function lock(password) {
  if (!crypto.subtle) return {password}; // not over HTTPS: then the server makes it
  const text = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
  const salt = text(crypto.getRandomValues(new Uint8Array(16))), code = new TextEncoder();
  const key = await crypto.subtle.importKey('raw', code.encode(password.normalize('NFC')), 'PBKDF2', false, ['deriveBits']);
  return {salt, password: text(await crypto.subtle.deriveBits({name: 'PBKDF2', hash: 'SHA-256', salt: code.encode(salt), iterations: 600000}, key, 256))};
}

async function editChannel(c, parent) {
  const a = await ask(c ? 'Edit "' + c.name + '"' : 'New channel', null, [['name', 'Name', c?.name], ['topic', 'Topic', c?.topic], ['description', 'Description, with BB code such as [b]bold[/b] or simple HTML', c?.description, 'tall'],
    ['password', c?.locked ? 'New password (empty: as it is)' : 'Password (may stay empty), encrypts the whole channel', '', 'password'], ...(c?.locked ? [['open', 'Take the password away', false, 'check']] : []), ['limit', 'Most people (0: no limit)', c?.limit || 0, 'number'],
    ['moderated', 'Moderated: only with talk power', c?.moderated, 'check'], ['text', 'Only for writing: nobody goes into it', c?.text, 'check'],
    ...RANKS.map(([k, text]) => [k, 'Needed rank to ' + text + ' (0: everybody)', c?.[k] || 0, 'number']), ['main', 'Default: everybody arrives here', c?.main, 'check']], c ? 'Save' : 'Create');
  if (!a) return;
  const {password: secret, open, ...rest} = a;
  const password = secret && await lock(secret);
  act({t: 'channel', ...(c ? {channel: c.id} : {parent, temporary: false}), ...rest, ...(password ? password : open ? {password: ''} : {})});
}

// ---- groups and permissions

const PARTS = {'': 'Everything', voice: 'Voice', video: 'Video', chat: 'Chat', files: 'Files', sounds: 'Sounds', whiteboard: 'Whiteboard', channel: 'Channels', member: 'People', quiet: 'Quiet', group: 'Groups', server: 'Server', web: 'Web panel', rules: 'Automations', bot: 'Bots'};
let place = 0;

async function groups(main, header, id) {
  const chosen = state.groups.find(g => String(g.id) === id) || state.groups[0];
  if (may('group.edit')) header.append(button([icon('plus'), 'New group'], async () => { const a = await ask('New group', 'Its rank has to be below your own (' + state.rank + ').', [['name', 'Name', ''], ['rank', 'Rank', 1, 'number'], ['prefix', 'Prefix before the names (may stay empty)', ''], ['channel', 'Only for channels: people have it in one channel, not everywhere', false, 'check']], 'Create'); if (a) act({t: 'groupEdit', ...a}, 'Created'); }, 'main'));
  const list = h('div', {class: 'column'}, h('div', {}, state.groups.map(g => h('button', {type: 'button', class: 'pick' + (g === chosen ? ' here' : ''), onclick: () => { location.hash = '#/groups/' + g.id; }}, crest(state, g), h('span', {class: 'grow'}, h('div', {class: 'strong cut'}, g.name), h('div', {class: 'quiet small'}, (g.channel ? 'In channels   ' : '') + 'Rank ' + g.rank + (g.prefix ? '   ' + g.prefix : '')))))));
  const g = chosen, detail = h('div', {class: 'column'});
  main.append(h('div', {class: 'grid list-detail'}, list, detail));
  const name = h('input', {value: g.name}), rank = h('input', {type: 'number', value: g.rank, disabled: g.everybody}), prefix = h('input', {value: g.prefix, maxlength: 15});
  const from = choice([[0, 'nobody'], ...state.groups.filter(x => x.rank < g.rank && x.channel === g.channel).map(x => [x.id, x.name])], g.parent, null, {disabled: g.everybody});
  const file = h('input', {type: 'file', accept: 'image/*', hidden: true, onchange: e => e.target.files[0] && giveIcon(g, e.target.files[0])});
  detail.append(h('div', {class: 'card'}, h('div', {class: 'body row wrap'}, crest(state, g, 'large'), h('div', {class: 'grow'}, h('h1', {}, g.name), h('div', {class: 'quiet'}, g.everybody ? 'Counts for all' : (g.channel ? 'Only in the channels where somebody has it. ' : '') + 'Rank ' + g.rank)),
    g.edit && [file, button('Icon', e => g.icon ? openMenu(e.currentTarget, [['Another picture…', () => file.click()], ['None', () => act({t: 'groupIconDelete', group: g.id}, 'The icon is gone')]]) : file.click())],
    g.give && button('Privilege key', () => act({t: 'keyMake', group: g.id})),
    g.edit && !g.everybody && button('Delete', async () => { if (await ask('Delete the group "' + g.name + '"?', 'Everybody in it loses it.', [], 'Delete', true)) act({t: 'groupDelete', group: g.id}, 'Deleted'); })),
    g.edit && h('div', {class: 'body fields'}, field('Name', name), field('Rank', rank), field('Prefix', prefix), field('Inherits from', from),
      button('Save', () => act({t: 'groupEdit', group: g.id, name: name.value, rank: +rank.value, prefix: prefix.value, parent: +from.value}, 'Saved'), 'main'))));
  detail.append(await nodes({group: g.id}));
}

async function giveIcon(g, file) {
  try {
    const picture = await createImageBitmap(file), c = document.createElement('canvas'), scale = 32 / Math.max(picture.width, picture.height);
    c.width = c.height = 32;
    const w = picture.width * scale, high = picture.height * scale;
    c.getContext('2d').drawImage(picture, (32 - w) / 2, (32 - high) / 2, w, high);
    const blob = await new Promise(done => c.toBlob(done, 'image/png'));
    const ticket = (await act({t: 'upload', icon: g.id, name: 'icon.png', size: blob.size, number: 1}))?.find(m => m.t === 'upload');
    if (!ticket?.word) throw new Error(ticket?.problem || 'The server did not take it.');
    const r = await fetch('files/' + ticket.word, {method: 'PUT', body: blob});
    if (!r.ok) throw new Error('The server did not take it.');
    toast('The group has a new icon', 'good');
    setTimeout(tick, 300);
  } catch (e) { toast('This picture cannot be used. ' + e.message, 'bad'); }
}

/** All permissions of a group or a person, with a switch each: no, nothing, yes. */
async function nodes(whose) {
  const box = h('div', {class: 'column'});
  async function show() {
    const m = (await act({t: 'inspect', ...whose, channel: place}))?.find(x => x.t === 'inspect');
    if (!m) return;
    const set = async (node, to) => {
      const old = m.rows.find(r => r.node === node)?.own || '', kind = whose.group ? 'groupNode' : 'memberNode', scope = place ? place + ':' : '';
      const ok = to ? await act({t: kind, ...whose, node: scope + (to === 'deny' ? '-' : '') + node, on: true}) : old && await act({t: kind, ...whose, node: scope + (old === 'deny' ? '-' : '') + node, on: false});
      if (ok) show();
    };
    const three = (node, own) => h('span', {class: 'three', role: 'group', 'aria-label': node}, [['deny', 'close', 'no', 'Forbid'], ['', 'none', '', 'Nothing here'], ['allow', 'yes', 'yes', 'Allow']].map(([v, i, cls, label]) => h('button', {type: 'button', class: (own === v ? 'here ' + cls : ''), title: label, 'aria-label': label, 'aria-pressed': String(own === v), disabled: !m.edit, onclick: () => set(node, v)}, icon(i))));
    const why = r => h('span', {class: 'small ' + (r.yes ? '' : 'quiet')}, r.own === 'deny' ? h('span', {class: 'tag bad'}, 'forbidden') : r.own ? h('span', {class: 'tag good'}, 'allowed') : r.yes ? 'allowed by ' + (r.from === '*' ? 'an own one' : r.from) + (r.because !== r.node ? ' (' + r.because + ')' : '') : r.because ? 'forbidden by ' + r.from : 'not allowed');
    const parts = new Map();
    for (const r of m.rows) if (!r.node.includes('*')) { const p = r.node.split('.')[0]; parts.set(p, [...(parts.get(p) || []), r]); }
    const own = node => m.rows.find(r => r.node === node)?.own || '';
    const more = h('input', {placeholder: 'Another one, such as chat.* or a name that a bot uses', 'aria-label': 'Another permission'});
    box.replaceChildren(h('div', {class: 'row wrap'}, h('span', {class: 'quiet'}, 'Counts for'), h('div', {}, choice([[0, 'the whole server'], ...state.channels.map(c => [c.id, 'the channel ' + c.name])], place, v => { place = +v; show(); }, {'aria-label': 'Where'})),
      m.elsewhere.length > 0 && h('span', {class: 'quiet small'}, 'Also some in: ' + m.elsewhere.map(c => space(c)?.name).join(', '))),
      card('Everything', null, three('*', own('*'))),
      ...[...parts].map(([p, rows]) => card(PARTS[p] || p, h('div', {class: 'nodes'}, rows.map(r => h('div', {}, h('span', {class: 'grow', title: r.node}, r.text || r.node), r.until > 0 && h('span', {class: 'quiet small'}, 'until ' + when(r.until)), why(r), three(r.node, r.own)))), three(p + '.*', own(p + '.*')))),
      m.edit && h('div', {class: 'row'}, h('div', {class: 'grow'}, more), button('Allow', () => more.value && set(more.value.trim(), 'allow')), button('Forbid', () => more.value && set(more.value.trim(), 'deny'))));
  }
  await show();
  return box;
}

// ---- the rest

function rules(main, header, id) { return rulesPage(state, main, header, id); }

async function bots(main, header) {
  const all = (await act({t: 'bots'}))?.find(m => m.t === 'bots')?.bots || [];
  const show = said => {
    const token = said?.find(m => m.t === 'bot')?.token;
    if (!token) return;
    const text = h('input', {value: token, readonly: true, 'aria-label': 'Token', onfocus: e => e.target.select()});
    const d = h('dialog', {onclose: () => { d.remove(); draw(); }}, h('div', {class: 'column'}, h('div', {}, h('h2', {}, 'The token of the bot'), h('p', {class: 'quiet'}, 'It is shown only now. Whoever has it can do what the bot can.')), text,
      h('div', {class: 'row end'}, button('Copy', () => navigator.clipboard.writeText(token).then(() => toast('Copied', 'good'), () => text.select())), button('Done', () => d.close(), 'main'))));
    document.body.append(d);
    d.showModal();
  };
  header.append(button([icon('plus'), 'New bot'], async () => { const a = await ask('New bot', 'At first it may do what everybody may. Give it a group afterwards.', [['name', 'Name', '']], 'Create'); if (a) show(await act({t: 'bot', name: a.name})); }, 'main'));
  const here = location.origin + location.pathname.replace(/[^/]*$/, '');
  main.append(h('div', {class: 'column'}, card(null, all.length ? h('div', {class: 'lines'}, all.map(b => h('div', {}, face(b), h('div', {class: 'grow'}, h('a', {href: '#/people/' + b.member}, b.name), h('div', {class: 'quiet small'}, b.seen ? 'last used ' + when(b.seen) : 'never used')), groupsOf(b.groups).map(g => chip(state, g)),
    button(icon('more'), e => openMenu(e.currentTarget, [['Groups and permissions', () => { location.hash = '#/people/' + b.member; }],
      ['New token…', async () => { if (await ask('A new token for "' + b.name + '"?', 'The old one stops working at once.', [], 'New token', true)) show(await act({t: 'botToken', member: b.member})); }], '-',
      ['Delete…', async () => { if (await ask('Delete the bot "' + b.name + '"?', 'Its token stops working at once.', [], 'Delete', true) && await act({t: 'botDelete', member: b.member}, 'Deleted')) draw(); }, 'danger']]), 'plain', {'aria-label': 'What to do with ' + b.name})))) : empty('No bots yet. A bot is a program of yours that talks to this server over HTTP.')),
    card('How a bot talks to the server', h('div', {class: 'body'}, h('pre', {}, `# who and what is there
curl -H "Authorization: Bearer $TOKEN" ${here}api/state

# do something, with the same messages the client uses
curl -H "Authorization: Bearer $TOKEN" ${here}api/act \\
     -d '{"t":"say","to":"server","text":"Hello from a bot"}'

# hear what happens: join, leave, switch, chat, group, report, warning, kick, ban
curl -N -H "Authorization: Bearer $TOKEN" ${here}api/events`)))));
}

let days = 7;
async function stats(main, header) {
  let m;
  try { m = await api('stats?days=' + days); } catch (e) { return failed(e); }
  header.append(pills([[1, '24 hours'], [7, '7 days'], [30, '30 days'], [90, '90 days']], days, v => { days = v; draw(); }));
  const points = (i, f) => m.rows.map((r, n) => ({time: m.first + n * m.step, value: f ? f(r[i]) : r[i]}));
  const sum = i => m.rows.reduce((a, r) => a + r[i], 0);
  const tile = (label, value) => h('div', {class: 'card tile'}, h('span', {class: 'quiet'}, label), h('b', {}, value));
  const most = Math.max(1, ...m.people.map(p => p.online));
  main.append(h('div', {class: 'column'},
    h('div', {class: 'grid tiles'}, tile('Most people at once', Math.max(...m.rows.map(r => r[0]))), tile('Visits', number(sum(5))), tile('Messages', number(sum(1))), tile('Files', number(sum(2))), tile('Talked', long(sum(3))), tile('Sent to people', size(sum(4)))),
    h('div', {class: 'grid two'},
      overTime('Most people at once', points(0), {step: m.step, line: true, text: v => v + (v === 1 ? ' person' : ' people')}), overTime('Messages', points(1), {step: m.step, text: v => number(v) + (v === 1 ? ' message' : ' messages')}),
      overTime('Minutes talked', points(3, v => v / 60), {step: m.step, text: v => long(v * 60)}), overTime('Visits', points(5), {step: m.step, text: v => number(v) + (v === 1 ? ' visit' : ' visits')})),
    week(m.week),
    card('Most active people', h('div', {class: 'scroll'}, h('table', {}, h('tr', {}, h('th', {}, 'Name'), h('th', {}, 'Time here'), h('th', {class: 'n'}, ''), h('th', {class: 'n'}, 'Talked'), h('th', {class: 'n'}, 'Messages'), h('th', {class: 'n'}, 'Visits')),
      m.people.slice(0, 50).map(p => h('tr', {}, h('td', {}, h('a', {href: '#/people/' + p.member}, p.name)), h('td', {}, meter(p.online / most)), h('td', {class: 'n'}, long(p.online)), h('td', {class: 'n'}, long(p.voice)), h('td', {class: 'n'}, number(p.messages)), h('td', {class: 'n'}, number(p.visits)))))), h('span', {class: 'quiet small'}, 'since the server exists'))));
}

function meter(part) {
  const i = h('i');
  i.style.width = Math.round(part * 100) + '%';
  return h('div', {class: 'meter'}, i);
}

const size = b => b < 1e6 ? Math.round(b / 1e3) + ' KB' : b < 1e9 ? (b / 1e6).toFixed(1) + ' MB' : (b / 1e9).toFixed(1) + ' GB';

function server(main) {
  const name = h('input', {value: state.name, maxlength: 60}), slots = h('input', {type: 'number', min: 0, value: state.slots}), welcome = h('textarea', {rows: 3, placeholder: 'Leave empty to keep the one that is there'}), password = h('input', {type: 'password', autocomplete: 'new-password', placeholder: state.password ? 'as it is' : 'none'});
  const codec = choice([['opus', 'Opus: best sound, 64 kbit/s per speaker'], ['adpcm', 'ADPCM: simple, 200 kbit/s per speaker']], state.codec);
  main.append(h('div', {class: 'grid two'},
    may('server.edit') && card('Server', h('div', {class: 'body column'}, field('Name', name), field('Welcome message', welcome), field('New password', password), field('Voice codec', codec),
      h('div', {class: 'row end'}, state.password && button('Take the password away', async () => { if (await ask('Take the password away?', 'Then everybody who knows the address can join.', [], 'Take away', true)) act({t: 'server', password: ''}, 'The server has no password now'); }),
        button('Save', () => act({t: 'server', name: name.value, codec: codec.value, ...(welcome.value ? {welcome: welcome.value} : {}), ...(password.value ? {password: password.value} : {})}, 'Saved'), 'main')))),
    may('server.slots') && card('Slots', h('div', {class: 'body column'}, field('How many people can be here at the same time (0: no limit)', slots), h('div', {class: 'row end'}, button('Save', () => act({t: 'slots', slots: +slots.value}, 'Saved'), 'main'))))));
}

start();
