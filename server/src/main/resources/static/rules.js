// The editor for automations: blocks to drag, or a script.
import {h, icon, api, act, failed, button, card, choice, toggle, pills, empty, ask, toast, when, openMenu} from './base.js';

const EVENTS = [['join', 'somebody connects'], ['leave', 'somebody leaves'], ['switch', 'somebody switches to a channel'], ['chat', 'somebody writes'], ['group', 'somebody gets or loses a group'],
  ['report', 'somebody is reported'], ['warning', 'somebody is warned'], ['kick', 'somebody is kicked'], ['ban', 'somebody is banned'], ['time', 'it is time'], ['test', 'only with "Run now"']];
const DAYS = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
const HOW = [['=', 'is'], ['!=', 'is not'], ['contains', 'contains'], ['starts', 'starts with'], ['<', 'is less than'], ['>', 'is more than'], ['group', 'person is in group'], ['!group', 'person is not in group'], ['channel', 'person is in channel'], ['!channel', 'person is not in channel']];
const WORDS = ['name', 'channel', 'text', 'by', 'group', 'people', 'visits', 'idle', 'online', 'time', 'date', 'weekday', 'random'];
const CATS = {talk: ['Talk', 'var(--talk)'], people: ['People', 'var(--people)'], channels: ['Channels', 'var(--channels)'], logic: ['Flow', 'var(--logic)'], memory: ['Memory', 'var(--memory)']};

const SAY = [['channel', 'to the channel'], ['person', 'to the person'], ['server', 'to everybody']];
/** Parts are words, or [name, kind, hint]. */
const BLOCKS = {
  say: {cat: 'talk', name: 'Say', make: {to: 'channel', channel: 0, text: 'Hello {name}'}, parts: ['Say', ['text', 'text'], ['to', SAY], ['channel', 'here', s => s.to === 'channel']]},
  sound: {cat: 'talk', name: 'Play a sound', make: {sound: '', channel: 0}, parts: ['Play', ['sound', 'sound'], 'in', ['channel', 'here']]},
  poke: {cat: 'talk', name: 'Poke the person', make: {text: ''}, parts: ['Poke the person:', ['text', 'text']]},
  warn: {cat: 'talk', name: 'Warn the person', make: {text: ''}, parts: ['Warn the person:', ['text', 'text']]},
  move: {cat: 'people', name: 'Move the person', make: {channel: 0}, parts: ['Move the person to', ['channel', 'channel']]},
  group: {cat: 'people', name: 'Give or take a group', make: {on: true, group: 0, minutes: 0}, parts: [['on', [['true', 'Give the group'], ['false', 'Take the group']]], ['group', 'group'], 'for', ['minutes', 'number', s => s.on], 'minutes (0: for ever)']},
  talk: {cat: 'people', name: 'Let the person talk', make: {on: true}, parts: [['on', [['true', 'Give talk power'], ['false', 'Take talk power']]], 'to the person']},
  kickChannel: {cat: 'people', name: 'Kick from the channel', make: {text: ''}, parts: ['Kick the person from the channel:', ['text', 'text']]},
  kick: {cat: 'people', name: 'Kick from the server', make: {text: ''}, parts: ['Kick the person from the server:', ['text', 'text']]},
  ban: {cat: 'people', name: 'Ban for a time', make: {minutes: 60, text: ''}, parts: ['Ban the person for', ['minutes', 'number'], 'minutes:', ['text', 'text']]},
  room: {cat: 'channels', name: 'Open a room', make: {text: 'Room of {name}', channel: 0}, parts: ['Open a room called', ['text', 'text'], 'below', ['channel', 'top'], 'and move the person there']},
  edit: {cat: 'channels', name: 'Change a channel', make: {field: 'topic', channel: 0, text: ''}, parts: ['Set the', ['field', [['name', 'name'], ['topic', 'topic'], ['description', 'description']]], 'of', ['channel', 'channel'], 'to', ['text', 'text']]},
  if: {cat: 'logic', name: 'If … then', make: {a: '{text}', is: '=', b: '', then: [], else: []}, parts: ['If', ['a', 'text', s => !/group|channel/.test(s.is)], ['is', HOW], ['b', 'text', s => !/group|channel/.test(s.is)], ['group', 'group', s => /group/.test(s.is)], ['channel', 'channel', s => /channel/.test(s.is)]], inside: [['then', ''], ['else', 'else']]},
  each: {cat: 'logic', name: 'For each person here', make: {steps: []}, parts: ['For each person on the server'], inside: [['steps', '']]},
  repeat: {cat: 'logic', name: 'Repeat', make: {times: '3', steps: []}, parts: ['Repeat', ['times', 'short'], 'times'], inside: [['steps', '']]},
  wait: {cat: 'logic', name: 'Wait', make: {seconds: '5'}, parts: ['Wait', ['seconds', 'short'], 'seconds']},
  stop: {cat: 'logic', name: 'Stop', make: {}, parts: ['Stop here']},
  set: {cat: 'memory', name: 'Remember', make: {name: 'count', text: '0'}, parts: ['Remember', ['name', 'name'], '=', ['text', 'text']]},
  add: {cat: 'memory', name: 'Add to a number', make: {name: 'count', text: '1'}, parts: ['Add', ['text', 'short'], 'to', ['name', 'name']]},
  log: {cat: 'memory', name: 'Note', make: {text: ''}, parts: ['Note for the author:', ['text', 'text']]},
};

const EXAMPLES = [
  ['Greet newcomers', 'Says hello to those who are here for the first time.', {on: {event: 'join'}, steps: [{do: 'if', a: '{visits}', is: '=', b: '1', then: [{do: 'say', to: 'person', channel: 0, text: 'Welcome {name}! Have a look around.'}], else: []}]}],
  ['A room of one’s own', 'Whoever enters a certain channel gets a temporary one for themself.', {on: {event: 'switch', channel: 0}, steps: [{do: 'room', text: 'Room of {name}', channel: 0}]}],
  ['Away from the keyboard', 'Every minute, moves people who did nothing for half an hour.', {on: {event: 'time', every: 1}, steps: [{do: 'each', steps: [{do: 'if', a: '{idle}', is: '>', b: '1800', then: [{do: 'if', is: '!channel', channel: 0, a: '', b: '', then: [{do: 'move', channel: 0}], else: []}], else: []}]}]}],
  ['Good evening', 'Tells everybody something at a certain time.', {on: {event: 'time', at: '20:00', days: [5]}, steps: [{do: 'say', to: 'server', channel: 0, text: 'It is {weekday}, {time}: the rehearsal starts!'}]}],
  ['Dice', 'Answers when somebody writes !dice.', {on: {event: 'chat', starts: '!dice'}, steps: [{do: 'say', to: 'channel', channel: 0, text: '{name} rolls {random} of 100'}]}],
  ['A script', 'The same freedom as a bot, in JavaScript.', {on: {event: 'chat', starts: '!top'}, code: "// !top names those who were here most often\nvar all = server.people().sort(function (a, b) { return b.visits - a.visits; });\nvar names = all.slice(0, 3).map(function (p, i) { return (i + 1) + '. ' + p.name + ' (' + p.visits + ' visits)'; });\nserver.say(names.join('\\n'), event.channel);\n"}],
];

const HELP = `event                       what happened: event.name, .who, .member, .channel, .text, .by …
server.people()             everybody here, each with the same facts
server.channels(), .groups()
server.say(text, channel)   without a channel: to everybody
server.tell(person, text), .poke(…), .warn(…)
server.sounds(), .play(sound, channel)
server.move(person, channel), .kick(person, why)
server.ban(person, minutes, why)
server.give(person, group, minutes), .take(person, group)
server.room(person, name, below)
server.edit(channel, {topic: "…", description: "…"})
memory.get(name, otherwise), memory.set(name, value)
wait(seconds), log(text)`;

const copy = x => JSON.parse(JSON.stringify(x));
let last; // the text field used last, for the words

export async function rulesPage(state, main, header, id) {
  const may = n => state.may.includes(n);
  let all;
  try { all = await api('rules'); } catch (e) { failed(e); return; }
  const back = () => { location.hash = '#/rules'; };
  if (id) {
    const r = all.find(x => String(x.id) === id);
    const made = id.startsWith('new') ? {name: 'New automation', on: true, body: copy(EXAMPLES[+id.slice(3)]?.[2] || {on: {event: 'join'}, steps: []}), author: state.me} : r;
    if (!made) return back();
    if (id.startsWith('new') && EXAMPLES[+id.slice(3)]) made.name = EXAMPLES[+id.slice(3)][0];
    return editor(state, main, header, made, may, back);
  }
  header.append(button([icon('plus'), 'New automation'], () => { location.hash = '#/rules/new'; }, 'main'));
  main.append(h('div', {class: 'column'},
    card(null, all.length ? h('div', {class: 'lines'}, all.map(r => h('div', {},
      h('input', {type: 'checkbox', checked: r.on, 'aria-label': 'On', onchange: async e => { if (!await act({t: 'ruleOn', rule: r.id, on: e.target.checked}, e.target.checked ? 'Switched on' : 'Switched off')) e.target.checked = !e.target.checked; }}),
      h('div', {class: 'grow'}, h('a', {href: '#/rules/' + r.id, class: 'strong'}, r.name), h('div', {class: 'quiet small'}, 'When ' + told(state, r.body.on) + ' · by ' + (r.authorName || 'somebody unknown'))),
      r.problem ? h('span', {class: 'tag bad cut', title: r.problem}, r.problem) : null,
      h('span', {class: 'quiet small'}, r.runs ? 'ran ' + r.runs + ' times, last ' + when(r.last) : 'did not run yet'),
      button(icon('more'), e => openMenu(e.currentTarget, [
        ['Edit', () => { location.hash = '#/rules/' + r.id; }], r.author === state.me && ['Run now', () => run(r.id)],
        ['Copy', () => act({t: 'rule', name: r.name + ' (copy)', on: false, body: r.body}, 'Copied').then(() => dispatchEvent(new Event('hashchange')))], '-',
        ['Delete', async () => { if (await ask('Delete "' + r.name + '"?', 'What it remembers is deleted too.', [], 'Delete', true) && await act({t: 'ruleDelete', rule: r.id}, 'Deleted')) dispatchEvent(new Event('hashchange')); }, 'danger']]), 'plain', {'aria-label': 'More'}))))
      : empty('No automations yet. Start with one of these examples:')),
    h('h2', {}, 'Examples'),
    h('div', {class: 'examples'}, EXAMPLES.map(([name, text], i) => (i < 5 || may('rules.script')) && h('button', {type: 'button', onclick: () => { location.hash = '#/rules/new' + i; }}, h('div', {class: 'strong'}, name), h('div', {class: 'quiet small'}, text)))),
    h('p', {class: 'quiet small'}, 'An automation may do what its author may do at that moment. What one does never starts another one.')));
}

async function run(id) {
  try { await api('rules/' + id + '/run', {}); toast('Started', 'good'); } catch (e) { failed(e); }
}

function told(state, on) {
  const channel = state.channels.find(c => c.id === on.channel)?.name;
  if (on.event === 'time') return (on.every ? 'every ' + on.every + ' minutes' : 'it is ' + (on.at || '…')) + (on.days?.length ? ' on ' + on.days.map(d => DAYS[d - 1]).join(', ') : '');
  return (EVENTS.find(e => e[0] === on.event)?.[1] || '?') + (channel ? (on.event === 'switch' ? ' "' : ' in "') + channel + '"' : '') + (on.starts ? ' "' + on.starts + '…"' : '');
}

function editor(state, main, header, rule, may, back) {
  const body = copy(rule.body);
  const name = h('input', {value: rule.name, 'aria-label': 'Name', maxlength: 60});
  const on = toggle('On', rule.on);
  let changed = !rule.id;
  const touched = () => { changed = true; };
  header.replaceChildren(...[button(icon('back'), async () => { if (!changed || await ask('Leave without saving?', 'Your changes are lost.', [], 'Leave', true)) back(); }, 'plain', {'aria-label': 'Back'}), h('div', {class: 'grow'}, name), on,
    rule.id && rule.author === state.me && button([icon('play'), 'Run now'], () => run(rule.id)),
    button('Save', async () => {
      const said = await act({t: 'rule', ...(rule.id ? {rule: rule.id} : {}), name: name.value, on: on.firstChild.checked, body}, 'Saved');
      if (!said) return;
      changed = false;
      const id = said.find(m => m.t === 'rule').rule;
      if (rule.id) dispatchEvent(new Event('hashchange')); else location.hash = '#/rules/' + id;
    }, 'main')].filter(Boolean));
  name.addEventListener('input', touched);

  const channels = first => [[0, first], ...state.channels.map(c => [c.id, c.name])];
  const groups = [[0, 'Choose…'], ...state.groups.map(g => [g.id, g.name])];
  const when = h('div');
  function drawWhen() {
    const e = body.on;
    const set = (k, v, again) => { touched(); if (v === undefined || v === 0 || v === '') delete e[k]; else e[k] = v; if (again) drawWhen(); };
    const parts = [h('span', {class: 'strong'}, 'When'), choice(EVENTS, e.event, v => { touched(); body.on = {event: v, ...(v === 'time' ? {at: '20:00'} : {})}; drawWhen(); })];
    if (['switch', 'chat', 'join', 'leave'].includes(e.event) && e.event !== 'join') parts.push(e.event === 'switch' ? 'namely' : 'in', choice(channels('any channel'), e.channel || 0, v => set('channel', +v)));
    if (e.event === 'chat') parts.push('starting with', h('input', {value: e.starts || '', placeholder: '!hello', class: 'short', oninput: x => set('starts', x.target.value)}));
    if (e.event === 'group') parts.push(choice([[0, 'any group'], ...groups.slice(1)], e.group || 0, v => set('group', +v)));
    if (e.event === 'time') {
      parts.push(choice([['at', 'at'], ['every', 'every']], e.every ? 'every' : 'at', v => { delete e.at; delete e.every; if (v === 'at') e.at = '20:00'; else e.every = 10; touched(); drawWhen(); }),
        e.every ? h('input', {type: 'number', min: 1, max: 1440, class: 'short', value: e.every, oninput: x => set('every', Math.max(1, +x.target.value || 1))}) : h('input', {type: 'time', value: e.at || '', oninput: x => set('at', x.target.value)}),
        e.every ? 'minutes, on' : 'on',
        h('span', {class: 'pills days', role: 'group', 'aria-label': 'Days'}, DAYS.map((d, i) => {
          const chosen = !e.days?.length || e.days.includes(i + 1);
          return h('button', {type: 'button', class: chosen ? 'here' : '', 'aria-pressed': String(chosen), onclick: () => {
            const now = new Set(e.days?.length ? e.days : [1, 2, 3, 4, 5, 6, 7]);
            if (!now.delete(i + 1)) now.add(i + 1);
            set('days', now.size === 7 || !now.size ? undefined : [...now].sort(), true);
          }}, d);
        })));
    }
    when.replaceChildren(h('div', {class: 'block', tint: 'var(--when)'}, h('div', {class: 'parts'}, parts)));
  }
  drawWhen();

  const work = h('div', {class: 'column'});
  const side = h('div');
  const editorBox = h('div', {class: 'editor'}, side, work);
  function drawWork() {
    if (body.code !== undefined) {
      const area = h('textarea', {class: 'code', spellcheck: 'false', value: body.code, rows: 20, 'aria-label': 'Script', oninput: e => { touched(); body.code = e.target.value; }, onkeydown: e => {
        if (e.key === 'Tab' && !e.shiftKey) { e.preventDefault(); e.target.setRangeText('    ', e.target.selectionStart, e.target.selectionEnd, 'end'); body.code = e.target.value; }
      }});
      work.replaceChildren(card('Script', h('div', {class: 'body'}, area)));
      side.replaceChildren(card('What it can use', h('div', {class: 'body'}, h('pre', {}, HELP))));
      editorBox.className = 'editor script';
      return;
    }
    editorBox.className = 'editor';
    side.replaceChildren(palette());
    work.replaceChildren(card('Do this', h('div', {class: 'body'}, list(body.steps, null)), h('span', {class: 'quiet small'}, 'Drag blocks here, or click them')), words());
  }

  function words() {
    return h('div', {class: 'words'}, h('span', {class: 'quiet small'}, 'Fill in:'), WORDS.map(w => h('button', {type: 'button', title: 'Puts it into the text you were writing', onmousedown: e => e.preventDefault(), onclick: () => {
      if (!last?.isConnected) return toast('Click into a text first.');
      last.setRangeText('{' + w + '}', last.selectionStart, last.selectionEnd, 'end');
      last.dispatchEvent(new Event('input'));
      last.focus();
    }}, '{' + w + '}')), h('span', {class: 'quiet small'}, 'and what the automation remembers, such as {count}'));
  }

  let dragged = null; // {step} from the palette, or {step, from} from the list
  const slot = only => h('div', {class: 'slot' + (only ? ' only' : '')}, only ? 'nothing yet' : null);

  /** Somewhere in a list is enough: the nearest place in it takes the block. */
  function drops(box, target) {
    const slots = () => [...box.children].filter(c => c.classList.contains('slot'));
    const clear = () => editorBox.querySelectorAll('.slot.over').forEach(s => s.classList.remove('over'));
    const nearest = e => slots().reduce((a, b) => far(b, e) < far(a, e) ? b : a);
    const far = (s, e) => { const r = s.getBoundingClientRect(); return Math.abs((r.top + r.bottom) / 2 - e.clientY); };
    box.addEventListener('dragover', e => {
      if (!dragged || contains(dragged.step, target)) return;
      e.preventDefault();
      e.stopPropagation();
      const s = nearest(e);
      if (!s.classList.contains('over')) { clear(); s.classList.add('over'); }
    });
    box.addEventListener('dragleave', e => { if (!box.contains(e.relatedTarget)) clear(); });
    box.addEventListener('drop', e => {
      if (!dragged || contains(dragged.step, target)) return;
      e.preventDefault();
      e.stopPropagation();
      const {step, from} = dragged;
      let to = slots().indexOf(editorBox.querySelector('.slot.over') || nearest(e));
      if (from) {
        const old = from.indexOf(step);
        from.splice(old, 1);
        if (from === target && old < to) to--;
      }
      target.splice(to, 0, step);
      dragged = null;
      touched();
      drawWork();
    });
    return box;
  }
  const contains = (step, target) => ['then', 'else', 'steps'].some(k => step[k] && (step[k] === target || step[k].some(x => contains(x, target))));

  function list(steps) {
    return drops(h('div', {}, steps.map((s, i) => [slot(), block(s, steps, i)]), slot(!steps.length)), steps);
  }

  function block(s, steps, i) {
    const def = BLOCKS[s.do];
    if (!def) return h('div', {class: 'block'}, 'Unknown block');
    const grip = h('span', {class: 'grip', title: 'Drag'}, icon('grip'));
    const again = () => { touched(); drawWork(); };
    const parts = def.parts.map(p => {
      if (typeof p === 'string') return h('span', {}, p);
      const [k, kind, shown] = p;
      if (shown && !shown(s)) return null;
      const text = (cls, more) => h('input', {class: cls, value: s[k] ?? '', 'aria-label': k, onfocus: e => { last = e.target; }, oninput: e => { touched(); s[k] = e.target.value; }, ...more});
      if (Array.isArray(kind)) return choice(kind, s[k], v => { s[k] = v === 'true' ? true : v === 'false' ? false : v; again(); }, {'aria-label': k});
      if (kind === 'channel') return choice(channels('Choose…'), s[k] || 0, v => { touched(); s[k] = +v; });
      if (kind === 'here') return choice(channels('of the person'), s[k] || 0, v => { touched(); s[k] = +v; });
      if (kind === 'top') return choice(channels('(at the top)'), s[k] || 0, v => { touched(); s[k] = +v; });
      if (kind === 'sound') return choice([['', state.sounds.length ? 'Choose…' : '(no sounds yet)'], ...state.sounds.map(x => [x.id, x.name])], s[k] || '', v => { touched(); s[k] = v; });
      if (kind === 'group') return choice(groups, s[k] || 0, v => { touched(); s[k] = +v; });
      if (kind === 'number') return h('input', {type: 'number', min: 0, class: 'short', value: s[k] ?? 0, 'aria-label': k, oninput: e => { touched(); s[k] = Math.max(0, +e.target.value || 0); }});
      return kind === 'text' ? text('wide') : text('short');
    });
    const tool = (name, label, f) => h('button', {type: 'button', title: label, 'aria-label': label, onclick: f}, icon(name));
    const b = h('div', {class: 'block', tint: CATS[def.cat][1]},
      h('div', {class: 'parts'}, grip, parts, h('span', {class: 'tools'},
        i > 0 && tool('up', 'Up', () => { steps.splice(i - 1, 2, s, steps[i - 1]); again(); }), i < steps.length - 1 && tool('down', 'Down', () => { steps.splice(i, 2, steps[i + 1], s); again(); }),
        tool('copy', 'Twice', () => { steps.splice(i + 1, 0, copy(s)); again(); }), tool('close', 'Delete', () => { steps.splice(i, 1); again(); }))),
      (def.inside || []).map(([k, label]) => [label && h('div', {class: 'small strong'}, label), h('div', {class: 'inside'}, list(s[k] ||= []))]));
    grip.addEventListener('mousedown', () => { b.draggable = true; });
    grip.addEventListener('mouseup', () => { b.draggable = false; });
    b.addEventListener('dragstart', e => { e.stopPropagation(); dragged = {step: s, from: steps}; e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', ''); });
    b.addEventListener('dragend', () => { b.draggable = false; dragged = null; });
    return b;
  }

  function palette() {
    return h('div', {class: 'palette'}, Object.entries(CATS).map(([cat, [title, color]]) => [h('h3', {}, title), Object.entries(BLOCKS).filter(([, d]) => d.cat === cat).map(([kind, d]) => {
      const fresh = () => ({do: kind, ...copy(d.make)});
      const b = h('button', {type: 'button', class: 'block', tint: color, draggable: 'true', onclick: () => { body.steps.push(fresh()); touched(); drawWork(); }}, d.name);
      b.addEventListener('dragstart', e => { dragged = {step: fresh()}; e.dataTransfer.effectAllowed = 'copyMove'; e.dataTransfer.setData('text/plain', ''); });
      b.addEventListener('dragend', () => { dragged = null; });
      return b;
    })]));
  }

  const kinds = h('div');
  function drawKinds() {
    kinds.replaceChildren(may('rules.script') ? pills([[false, 'Blocks'], [true, 'Script']], body.code !== undefined, async v => {
      if (v === (body.code !== undefined)) return;
      if ((v ? body.steps.length : body.code.trim()) && !await ask(v ? 'Change to a script?' : 'Change to blocks?', 'What is there now is not carried over.', [], 'Change', true)) return;
      if (v) { delete body.steps; body.code = EXAMPLES[5][2].code; } else { delete body.code; body.steps = []; }
      touched(); drawKinds(); drawWork();
    }) : '');
  }
  drawKinds();
  const memory = Object.entries(rule.memory || {});
  main.append(h('div', {class: 'column'}, h('div', {class: 'row wrap'}, h('div', {class: 'grow'}, when), kinds),
    rule.problem && h('p', {class: 'tag bad'}, 'Last run: ' + rule.problem),
    editorBox,
    (rule.said?.length || memory.length > 0) && h('div', {class: 'grid two'}, rule.said?.length > 0 && card('Notes', h('div', {class: 'body scroll'}, h('pre', {}, rule.said.join('\n')))), memory.length > 0 && card('Remembered', h('div', {class: 'body scroll'}, h('pre', {}, memory.map(([k, v]) => k + ' = ' + v).join('\n')))))));
  drawWork();
}
