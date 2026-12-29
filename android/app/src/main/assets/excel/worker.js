// Reads the workbook away from the screen's thread and hands out rows as the grid asks for them.
// In: { open: ArrayBuffer }, { sheet: index }, { rows: block, sheet: index }.
// Out: { names }, { sheet, … }, { rows: block, sheet, cells }, { error: 'locked' | 'broken' }.
importScripts('xlsx.full.min.js', 'sheet.js');

const MAX_ROWS = 100000;
const BLOCK = 200;
const OPTIONS = { type: 'array', dense: true, cellStyles: true, cellFormula: false, cellHTML: false, cellNF: true, sheetRows: MAX_ROWS, dateNF: 'yyyy-mm-dd' };

let bytes, kind, book, looks, fontName;
let current = { index: -1, rows: [], looks: [] };

const text = (path) => {
  const entry = book.files?.[path];
  return entry ? new TextDecoder().decode(new Uint8Array(entry.content)) : '';
};

function open(buffer) {
  bytes = new Uint8Array(buffer);
  kind = Sheet.kind(bytes);
  if (!kind) throw new Error('not a workbook');
  if (kind === 'zip') {
    // Only the workbook parts; each sheet is read when its tab is opened.
    book = XLSX.read(bytes, { ...OPTIONS, sheets: [], bookFiles: true });
    book.paths = Sheet.sheetPaths(text('xl/workbook.xml'), text('xl/_rels/workbook.xml.rels'));
    const theme = Object.keys(book.files).find((f) => /^xl\/theme\/.*\.xml$/.test(f));
    looks = Sheet.styles(text('xl/styles.xml'), theme ? text(theme) : '');
  } else if (kind === 'text') {
    // A web page or XML table saved as .xls; Korean sites often use EUC-KR.
    const head = new TextDecoder('latin1').decode(bytes.subarray(0, 2000));
    let charset = /(?:charset|encoding)\s*=\s*["']?([\w-]+)/i.exec(head)?.[1] || 'utf-8';
    if (/^ks_?c/i.test(charset)) charset = 'euc-kr';
    let decoder;
    try { decoder = new TextDecoder(charset); } catch { decoder = new TextDecoder(); }
    book = XLSX.read(decoder.decode(bytes), { ...OPTIONS, type: 'string', raw: true });
    looks = [];
  } else {
    book = XLSX.read(bytes, OPTIONS);
    looks = [];
  }
  const names = book.SheetNames.map((name, index) => ({ name, index }))
    .filter(({ index }) => !book.Workbook?.Sheets?.[index]?.Hidden);
  if (!names.length) throw new Error('no sheets');
  fontName = looks[0]?.font || '맑은 고딕';
  postMessage({ names });
}

function load(index) {
  current = { index, rows: [], looks: [] };
  const name = book.SheetNames[index];
  let sheet, xml = '';
  if (kind === 'zip') {
    const one = XLSX.read(bytes, { ...OPTIONS, sheets: index, bookFiles: true });
    sheet = one.Sheets[name];
    const entry = one.files[book.paths[index]];
    if (entry) xml = new TextDecoder().decode(new Uint8Array(entry.content));
  } else {
    sheet = book.Sheets[name];
  }
  const rows = sheet?.['!data'] ?? [];
  for (const row of rows) for (const cell of row ?? []) {
    if (cell?.t !== 'n' || cell.w != null || typeof cell.z !== 'string') continue;
    try { cell.w = XLSX.SSF.format(Sheet.plainFormat(cell.z), cell.v, { dateNF: OPTIONS.dateNF }); } catch { /* the plain number is shown */ }
  }
  const own = [...looks];
  const info = Sheet.scan(xml, MAX_ROWS, (r, c, style, formula) => {
    const row = rows[r] ??= [];
    const cell = row[c] ??= { t: 'z' };
    cell.look = style;
    if (formula) { cell.t = 's'; cell.w = cell.v = formula; cell.missing = true; }
  });

  // .xls: SheetJS gives the fill only.
  const byFill = new Map();
  if (kind !== 'zip') {
    own.push({});
    for (const row of rows) for (const cell of row ?? []) {
      const rgb = cell?.s?.patternType && cell.s.patternType !== 'none' && cell.s.fgColor?.rgb;
      if (!rgb || !/^[\da-f]{6}$/i.test(rgb)) continue;
      if (!byFill.has(rgb)) { byFill.set(rgb, own.length); own.push({ fill: '#' + rgb }); }
      cell.look = byFill.get(rgb);
    }
  }

  const range = sheet?.['!ref'] ? XLSX.utils.decode_range(sheet['!ref']) : null;
  let colCount = range ? range.e.c + 1 : 0;
  let rowCount = Math.max(range ? range.e.r + 1 : 0, rows.length);
  const merges = (sheet?.['!merges'] ?? []).filter((m) => m.s.r < rowCount);
  for (const row of rows) if (row && row.length > colCount) colCount = row.length;
  const capped = !!sheet?.['!fullref'] && XLSX.utils.decode_range(sheet['!fullref']).e.r >= MAX_ROWS;
  rowCount = Math.min(rowCount, MAX_ROWS);
  const empty = !rowCount || !colCount;
  // Some empty cells around the data, for long text to run over.
  colCount = Math.min(16384, Math.max(colCount + 3, 12));
  if (!capped) rowCount = Math.max(rowCount + 5, 30);

  const digit = /맑은|malgun|굴림|돋움|바탕|gulim|dotum/i.test(fontName) ? 8 : 7; // px of one "0" in the default font
  const colWidth = info.colWidth ? info.colWidth * digit : 9 * digit;
  const widths = new Float32Array(colCount).fill(colWidth);
  (sheet?.['!cols'] ?? []).forEach((col, c) => {
    if (c >= colCount || !col) return;
    if (col.hidden) widths[c] = 0;
    else if (kind === 'zip' && col.width) widths[c] = col.width * digit;
    else if (col.wpx) widths[c] = col.wpx;
  });
  const rowHeight = (info.rowHeight || 16.5) * 4 / 3;
  const heights = new Float32Array(rowCount).fill(rowHeight);
  const set = sheet?.['!rows'] ?? [];
  for (let r = 0; r < rowCount; r++) {
    if (set[r]?.hidden) heights[r] = 0;
    else if (set[r]?.hpt) heights[r] = set[r].hpt * 4 / 3;
    else for (let c = 0; c < (rows[r]?.length ?? 0); c++) { // no stored height: Excel fits it to the text when it opens the file
      const cell = rows[r][c], look = own[cell?.look ?? 0];
      if (!cell || cell.t === 'z' || !look) continue;
      const px = (look.size || 11) * 4 / 3;
      const lines = look.wrap ? Sheet.lineCount(cell.w ?? cell.v, widths[c] - 6, px) : 1;
      heights[r] = Math.max(heights[r], lines * px * 1.25 + 4);
    }
  }

  current = { index, rows, looks: own };
  postMessage({
    sheet: index, looks: own, widths, heights, rowCount, colCount, empty, block: BLOCK, capped: capped && MAX_ROWS,
    frozenRows: info.frozenRows, frozenCols: info.frozenCols, gridLines: info.gridLines, drawing: info.drawing,
    merges: merges.map(({ s, e }) => ({
      r0: s.r, c0: s.c, r1: Math.min(e.r, rowCount - 1), c1: Math.min(e.c, colCount - 1),
      cell: pack(rows[s.r]?.[s.c], s.c),
      // The far edges are stored on the far cells.
      right: own[rows[s.r]?.[e.c]?.look]?.right, bottom: own[rows[e.r]?.[s.c]?.look]?.bottom,
    })),
  }, [widths.buffer, heights.buffer]);
}

/** [column, text, type, look, colour of the number format, formula without a value] */
function pack(cell, c) {
  if (!cell) return null;
  const shown = cell.t === 'z' ? '' : String(cell.w ?? cell.v ?? '').slice(0, 32767);
  const tint = cell.t === 'n' && cell.z ? Sheet.formatColor(cell.z, cell.v) : null;
  const value = cell.t === 'n' || cell.t === 'd' ? shown.trim() : shown;
  if (!value && !cell.look) return null;
  return [c, cell.t === 'b' ? String(cell.v).toUpperCase() : value, cell.t, cell.look ?? 0, tint, !!cell.missing];
}

onmessage = ({ data }) => {
  try {
    if (data.open) open(data.open);
    else if (data.rows != null) {
      if (data.sheet !== current.index) return;
      const cells = current.rows.slice(data.rows * BLOCK, (data.rows + 1) * BLOCK)
        .map((row) => (row ? Array.from(row, pack).filter(Boolean) : []));
      postMessage({ rows: data.rows, sheet: data.sheet, cells });
    } else load(data.sheet);
  } catch (e) {
    console.error(e);
    postMessage({ error: /password|encrypt/i.test(String(e)) ? 'locked' : 'broken' });
  }
};
