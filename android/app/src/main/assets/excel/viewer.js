// Excel sheets (DocViewerActivity): a grid that draws only the cells near the screen; worker.js reads the file.
// State goes to the app as the page title: doc:ready, doc:error:locked, doc:error:broken.
const tell = (state) => { document.title = 'doc:' + state; };
const $ = (id) => document.getElementById(id);
const scroll = $('scroll');
const layers = Object.fromEntries(['top', 'left', 'corner', 'cols', 'rows'].map((id) => [id, $(id).firstElementChild]));
const HEAD_W = 44, HEAD_H = 24, FONT = 11;
const KEEP_BLOCKS = 40;

const worker = new Worker('worker.js');
let sheet = null; // what the worker says about the open tab, with column edges x and row edges y
let zoom = 1;
let blocks = new Map(); // block -> rows, or null while asked for
let painted = null;

worker.onerror = (e) => { console.error(e.message); tell('error:broken'); };
worker.onmessage = ({ data }) => {
  if (data.error) return tell('error:' + data.error);
  if (data.names) return showTabs(data.names);
  if (data.rows != null) {
    if (data.sheet !== sheet?.sheet) return;
    blocks.set(data.rows, data.cells);
    painted = null;
    return paintSoon();
  }
  showSheet(data);
};

function showTabs(names) {
  $('tabs').hidden = names.length < 2;
  for (const { name, index } of names) {
    const tab = document.createElement('button');
    tab.role = 'tab';
    tab.textContent = name;
    tab.dataset.index = index;
    tab.onclick = () => pick(tab);
    $('tabs').append(tab);
  }
  pick($('tabs').firstElementChild);
}

function pick(tab) {
  for (const t of $('tabs').children) t.ariaSelected = t === tab;
  tab.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  sheet = null;
  message('불러오는 중…');
  $('notice').hidden = true;
  worker.postMessage({ sheet: Number(tab.dataset.index) });
}

function message(text) {
  $('message').hidden = !text;
  $('message').textContent = text;
}

const edges = (sizes) => {
  const out = new Float64Array(sizes.length + 1);
  for (let i = 0; i < sizes.length; i++) out[i + 1] = out[i] + sizes[i];
  return out;
};

function showSheet(data) {
  const wanted = document.querySelector('#tabs [aria-selected=true]');
  if (data.sheet !== Number(wanted.dataset.index)) return; // another tab was tapped meanwhile
  sheet = { ...data, x: edges(data.widths), y: edges(data.heights) };
  blocks = new Map();
  const notes = [];
  if (data.capped) notes.push(`행이 많아 처음 ${data.capped.toLocaleString()}행만 보여 줍니다.`);
  if (data.drawing) notes.push('이 시트의 차트·그림은 표시되지 않습니다.');
  $('notice').textContent = notes.join(' ');
  $('notice').hidden = !notes.length;
  message(data.empty ? '빈 시트입니다.' : '');
  layout();
  scroll.scrollTo(0, 0);
  paint();
  tell('ready');
}

/** Sizes of the scrolling area, the headers and the frozen panes for the present zoom. */
function layout() {
  if (!sheet) return;
  const grid = $('grid'), w = HEAD_W * Math.min(zoom, 1.5), h = HEAD_H * Math.min(zoom, 1.5);
  // Frozen parts that would fill a phone screen scroll with the rest.
  const { x, y } = sheet;
  sheet.fc = x[Math.min(sheet.frozenCols, sheet.colCount)] * zoom < (grid.clientWidth - w) * 0.6 ? Math.min(sheet.frozenCols, sheet.colCount) : 0;
  sheet.fr = y[Math.min(sheet.frozenRows, sheet.rowCount)] * zoom < (grid.clientHeight - h) * 0.6 ? Math.min(sheet.frozenRows, sheet.rowCount) : 0;
  const fw = x[sheet.fc] * zoom, fh = y[sheet.fr] * zoom;
  const place = (el, left, top, width, height) => Object.assign(el.style, { left: left + 'px', top: top + 'px', width: width + 'px', height: height + 'px' });
  scroll.style.left = w + 'px';
  scroll.style.top = h + 'px';
  $('size').style.width = x[x.length - 1] * zoom + 1 + 'px';
  $('size').style.height = y[y.length - 1] * zoom + 1 + 'px';
  place($('origin'), 0, 0, w, h);
  place($('cols'), w, 0, grid.clientWidth - w, h);
  place($('rows'), 0, h, w, grid.clientHeight - h);
  place($('top'), w, h, grid.clientWidth - w, fh);
  place($('left'), w, h, fw, grid.clientHeight - h);
  place($('corner'), w, h, fw, fh);
  $('top').hidden = !fh;
  $('left').hidden = !fw;
  $('corner').hidden = !fw || !fh;
  sheet.headW = w;
  sheet.headH = h;
  painted = null;
}

let waiting = false;
function paintSoon() {
  if (waiting) return;
  waiting = true;
  requestAnimationFrame(() => { waiting = false; paint(); });
}

function rowAt(r) {
  const block = Math.floor(r / sheet.block);
  if (!blocks.has(block)) {
    for (const old of blocks.keys()) {
      if (blocks.size < KEEP_BLOCKS) break;
      if (old && blocks.get(old)) blocks.delete(old); // block 0 stays: the frozen rows are there
    }
    blocks.set(block, null);
    worker.postMessage({ rows: block, sheet: sheet.sheet });
  }
  return blocks.get(block)?.[r % sheet.block];
}

function paint() {
  if (!sheet || sheet.empty) return;
  const { x, y, fr, fc } = sheet;
  const left = scroll.scrollLeft, top = scroll.scrollTop;
  layers.top.style.transform = layers.cols.style.transform = `translateX(${-left}px)`;
  layers.left.style.transform = layers.rows.style.transform = `translateY(${-top}px)`;
  const r0 = Sheet.find(y, top / zoom), r1 = Sheet.find(y, (top + scroll.clientHeight) / zoom);
  const c0 = Sheet.find(x, left / zoom), c1 = Sheet.find(x, (left + scroll.clientWidth) / zoom);
  if (painted && r0 >= painted.r0 && r1 <= painted.r1 && c0 >= painted.c0 && c1 <= painted.c1) return;
  // Half a screen more on every side, so most scrolling moves what is already there.
  const dr = Math.min(60, r1 - r0 + 1 >> 1), dc = Math.min(20, c1 - c0 + 2 >> 1);
  const p = painted = {
    r0: Math.max(0, r0 - dr), r1: Math.min(sheet.rowCount - 1, r1 + dr),
    c0: Math.max(0, c0 - dc), c1: Math.min(sheet.colCount - 1, c1 + dc),
  };
  cells($('body'), p.r0, p.r1, p.c0, p.c1);
  if (fr) cells(layers.top, 0, fr - 1, p.c0, p.c1);
  if (fc) cells(layers.left, p.r0, p.r1, 0, fc - 1);
  if (fr && fc) cells(layers.corner, 0, fr - 1, 0, fc - 1);
  heads(layers.cols, p.c0, p.c1, fc, x, true);
  heads(layers.rows, p.r0, p.r1, fr, y, false);
}

function box(left, top, width, height, name) {
  const el = document.createElement('div');
  if (name) el.className = name;
  el.style.cssText = `left:${left}px;top:${top}px;width:${width}px;height:${height}px`;
  return el;
}

/** Column letters or row numbers; the frozen ones stay at their place. */
function heads(layer, from, to, frozen, edge, across) {
  const out = [];
  const size = Math.max(9, Math.min(13, 12 * zoom));
  const offset = across ? scroll.scrollLeft : scroll.scrollTop;
  const add = (i, fixed) => {
    const at = edge[i] * zoom, length = (edge[i + 1] - edge[i]) * zoom;
    if (!length) return;
    const el = across ? box(at, 0, length, sheet.headH) : box(0, at, sheet.headW, length);
    el.textContent = across ? Sheet.colName(i) : i + 1;
    el.style.fontSize = size + 'px';
    if (fixed) {
      el.dataset.fixed = '';
      el.style.background = '#f0f2f4';
      el.style.zIndex = 1;
      el.style.transform = across ? `translateX(${offset}px)` : `translateY(${offset}px)`;
    }
    out.push(el);
  };
  for (let i = Math.max(from, frozen); i <= to; i++) add(i, false);
  for (let i = 0; i < frozen; i++) add(i, true);
  layer.replaceChildren(...out);
}

const LINES = { thin: '1px solid', hair: '1px dotted', dotted: '1px dotted', dashed: '1px dashed', dashDot: '1px dashed', dashDotDot: '1px dashed',
  medium: '2px solid', mediumDashed: '2px dashed', mediumDashDot: '2px dashed', mediumDashDotDot: '2px dashed', slantDashDot: '2px dashed',
  thick: '3px solid', double: '3px double' };
const line = (b) => (b ? `${LINES[b.style] || '1px solid'} ${b.color}` : '');

const pen = document.createElement('canvas').getContext('2d');

function cells(layer, r0, r1, c0, c1) {
  const { x, y, merges, looks } = sheet;
  const out = [], over = [];
  const right = x[c1 + 1] * zoom, bottom = y[r1 + 1] * zoom;
  if (sheet.gridLines) {
    for (let c = c0; c <= c1; c++) if (x[c + 1] > x[c]) out.push(box(x[c + 1] * zoom - 1, y[r0] * zoom, 1, bottom - y[r0] * zoom, 'line'));
    for (let r = r0; r <= r1; r++) if (y[r + 1] > y[r]) out.push(box(x[c0] * zoom, y[r + 1] * zoom - 1, right - x[c0] * zoom, 1, 'line'));
  }
  const near = merges.filter((m) => m.r0 <= r1 && m.r1 >= r0 && m.c0 <= c1 && m.c1 >= c0);

  const add = (cell, r, c, rEnd, cEnd, spill, merge) => {
    const [, text, type, lookAt, tint, missing] = cell;
    const look = looks[lookAt] ?? {};
    const width = (x[cEnd + 1] - x[c]) * zoom, height = (y[rEnd + 1] - y[r]) * zoom;
    if (!width || !height) return;
    const el = box(x[c] * zoom - 1, y[r] * zoom - 1, width + 1, height + 1, 'cell'); // borders sit on the grid lines
    const s = el.style;
    if (look.fill) s.background = look.fill;
    else if (merge) s.background = '#fff';
    s.borderLeft = line(look.left);
    s.borderTop = line(look.top);
    s.borderRight = line(merge?.right ?? look.right);
    s.borderBottom = line(merge?.bottom ?? look.bottom);
    if (text) {
      const span = document.createElement('span');
      span.textContent = look.wrap ? text : text.replace(/\r?\n/g, ' ');
      const number = type === 'n' || type === 'd';
      const h = look.h && look.h !== 'general' ? look.h : number ? 'right' : type === 'b' || type === 'e' ? 'center' : 'left';
      let px = (look.size || FONT) * 4 / 3 * zoom;
      if (missing) el.classList.add('formula');
      if (look.bold) s.fontWeight = 'bold';
      if (look.italic) s.fontStyle = 'italic';
      if (look.underline || look.strike) s.textDecoration = (look.underline ? 'underline ' : '') + (look.strike ? 'line-through' : '');
      if (tint || look.color) s.color = tint || look.color;
      const pad = 3 * zoom;
      s.padding = `0 ${pad}px`;
      if (look.indent) s[h === 'right' ? 'paddingRight' : 'paddingLeft'] = pad + look.indent * 9 * zoom + 'px';
      if (number && !look.wrap) {
        // Phone fonts run wider than Excel's: shrink to fit, and like Excel never show a number cut short.
        pen.font = `${look.bold ? 'bold ' : ''}${px}px sans-serif`;
        const need = pen.measureText(text).width, room = width - 2 * pad - 2;
        if (need > room) {
          if (need * 0.5 <= room) px *= room / need;
          else span.textContent = '#'.repeat(Math.max(1, Math.floor(room / pen.measureText('#').width)));
        }
      }
      s.fontSize = px + 'px';
      s.justifyContent = /^center/.test(h) ? 'center' : h === 'right' ? 'flex-end' : 'flex-start';
      s.textAlign = /^center/.test(h) ? 'center' : h === 'right' ? 'right' : 'left';
      s.alignItems = look.v === 'top' ? 'flex-start' : look.v === 'center' ? 'center' : 'flex-end';
      if (look.wrap) el.classList.add('wrap');
      else if (spill > cEnd) { // text runs on over empty cells
        el.classList.add('spill');
        span.style.maxWidth = (x[spill + 1] - x[c]) * zoom - pad + 'px';
        span.style.overflow = 'hidden';
      }
      el.append(span);
    }
    (merge || spill > cEnd ? over : out).push(el);
  };

  for (let r = r0; r <= r1; r++) {
    if (y[r + 1] === y[r]) continue;
    const row = rowAt(r);
    if (!row) continue;
    const covered = near.filter((m) => m.r0 <= r && m.r1 >= r);
    for (let i = 0; i < row.length; i++) {
      const cell = row[i], c = cell[0];
      if (c > c1) break;
      let spill = c;
      if (cell[1] && cell[2] === 's' && !looks[cell[3]]?.wrap && !/center|right|fill/.test(looks[cell[3]]?.h || '')) {
        let next = i + 1;
        while (next < row.length && !row[next][1]) next++;
        spill = Math.min(next < row.length ? row[next][0] - 1 : sheet.colCount - 1, c + 30);
        for (const m of covered) if (m.c0 > c) spill = Math.min(spill, m.c0 - 1);
      }
      if (spill < c0 || covered.some((m) => c >= m.c0 && c <= m.c1)) continue;
      add(cell, r, c, r, c, spill, null);
    }
  }
  for (const m of near) add(m.cell ?? [m.c0, '', 'z', 0, null, false], m.r0, m.c0, m.r1, m.c1, m.c1, m);
  layer.replaceChildren(...out, ...over);
}

scroll.addEventListener('scroll', () => {
  if (!sheet) return;
  for (const el of document.querySelectorAll('#cols [data-fixed]')) el.style.transform = `translateX(${scroll.scrollLeft}px)`;
  for (const el of document.querySelectorAll('#rows [data-fixed]')) el.style.transform = `translateY(${scroll.scrollTop}px)`;
  paint();
}, { passive: true });
new ResizeObserver(() => { layout(); paint(); }).observe($('grid'));

// Two fingers: the headers stay readable and in place, so the page itself is not zoomed.
let pinch = null;
const spread = (t) => Math.hypot(t[0].clientX - t[1].clientX, t[0].clientY - t[1].clientY);
$('grid').addEventListener('touchstart', (e) => {
  if (e.touches.length === 2) pinch = { from: spread(e.touches), zoom };
}, { passive: true });
$('grid').addEventListener('touchmove', (e) => {
  if (!pinch || e.touches.length !== 2 || !sheet) return;
  e.preventDefault();
  const next = Math.max(0.4, Math.min(3, pinch.zoom * spread(e.touches) / Math.max(1, pinch.from)));
  const at = scroll.getBoundingClientRect();
  zoomTo(next, (e.touches[0].clientX + e.touches[1].clientX) / 2 - at.left, (e.touches[0].clientY + e.touches[1].clientY) / 2 - at.top);
}, { passive: false });
$('grid').addEventListener('touchend', () => { pinch = null; });
$('grid').addEventListener('touchcancel', () => { pinch = null; });

/** Zoom keeping the cell under the fingers ([px], [py] in the scrolling area) where it is. */
function zoomTo(next, px, py) {
  if (Math.abs(next - zoom) < 0.005) return;
  const cx = (scroll.scrollLeft + px) / zoom, cy = (scroll.scrollTop + py) / zoom;
  zoom = next;
  layout();
  scroll.scrollTo(cx * zoom - px, cy * zoom - py);
  paintSoon();
}

fetch('document').then((r) => r.arrayBuffer()).then((open) => worker.postMessage({ open }, [open])).catch((e) => {
  console.error(e);
  tell('error:broken');
});
