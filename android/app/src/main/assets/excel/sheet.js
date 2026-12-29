// What SheetJS leaves out of an .xlsx, read from its XML: cell looks, frozen panes, formulas without a stored value.
// No DOM here: worker.js, viewer.js and the tests (android/app/src/test/js) use it.
(function (root) {
  const attrs = (text) => {
    const out = {};
    for (const m of text.matchAll(/([\w:]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)) out[m[1]] = m[2] ?? m[3];
    return out;
  };
  const unescape = (s) => s.replace(/&(?:#x([\da-f]+)|#(\d+)|(lt|gt|quot|apos|amp));/gi, (_, h, d, n) =>
    n ? { lt: '<', gt: '>', quot: '"', apos: "'", amp: '&' }[n.toLowerCase()] : String.fromCodePoint(Math.min(parseInt(h ?? d, h ? 16 : 10), 0x10ffff)));
  const on = (a) => a.val == null || (a.val !== '0' && a.val !== 'false' && a.val !== 'none');

  /** 'zip', 'cfb', 'biff' (old .xls without a container), 'text' (HTML or XML saved as .xls) or null. */
  function kind(bytes) {
    if (bytes[0] === 0x50 && bytes[1] === 0x4b) return 'zip';
    if (bytes[0] === 0xd0 && bytes[1] === 0xcf) return 'cfb';
    if (bytes[0] === 0x09 && [0, 2, 4, 8].includes(bytes[1]) && bytes.length > 8) return 'biff';
    let i = bytes[0] === 0xef && bytes[1] === 0xbb ? 3 : 0;
    while (bytes[i] === 0x20 || bytes[i] === 0x0a || bytes[i] === 0x0d || bytes[i] === 0x09) i++;
    return bytes[i] === 0x3c ? 'text' : null;
  }

  // Excel's fixed palette, from index 8 (0 to 7 repeat its start).
  const PALETTE = ('000000 FFFFFF FF0000 00FF00 0000FF FFFF00 FF00FF 00FFFF 800000 008000 000080 808000 800080 008080 C0C0C0 808080 ' +
    '9999FF 993366 FFFFCC CCFFFF 660066 FF8080 0066CC CCCCFF 000080 FF00FF FFFF00 00FFFF 800080 800000 008080 0000FF ' +
    '00CCFF CCFFFF CCFFCC FFFF99 99CCFF FF99CC CC99FF FFCC99 3366FF 33CCCC 99CC00 FFCC00 FF9900 FF6600 666699 969696 ' +
    '003366 339966 003300 333300 993300 993366 333399 333333').split(' ');

  /** Theme colours in the order cells refer to them (light 1, dark 1, light 2, dark 2, accents…). */
  function themeColors(xml) {
    const scheme = /<(?:\w+:)?clrScheme\b[\s\S]*?<\/(?:\w+:)?clrScheme>/.exec(xml || '');
    const list = scheme ? [...scheme[0].matchAll(/<(?:\w+:)?(?:sysClr\b[^>]*lastClr|srgbClr\b[^>]*val)="([\da-fA-F]{6})"/g)].map((m) => m[1]) : [];
    return [list[1], list[0], list[3], list[2], ...list.slice(4)];
  }

  function color(a, theme, palette) {
    let hex;
    if (a.rgb) hex = a.rgb.slice(-6);
    else if (a.theme != null) hex = theme[+a.theme];
    else if (a.indexed != null) hex = palette[+a.indexed < 8 ? +a.indexed : +a.indexed - 8];
    if (!/^[\da-fA-F]{6}$/.test(hex || '')) return null;
    const tint = Math.max(-1, Math.min(1, parseFloat(a.tint) || 0));
    return '#' + [0, 2, 4].map((i) => {
      const c = parseInt(hex.slice(i, i + 2), 16);
      return Math.round(tint < 0 ? c * (1 + tint) : c + (255 - c) * tint).toString(16).padStart(2, '0');
    }).join('');
  }

  /** One look per cell style index: { bold, italic, underline, strike, color, size, font, fill, h, v, wrap, indent, left, right, top, bottom }. */
  function styles(xml, themeXml) {
    const theme = themeColors(themeXml);
    const custom = [...(/<(?:\w+:)?indexedColors\b[\s\S]*?<\/(?:\w+:)?indexedColors>/.exec(xml)?.[0] ?? '').matchAll(/rgb="([\da-fA-F]+)"/g)];
    const palette = custom.length ? custom.map((m) => m[1].slice(-6)).slice(8) : PALETTE;
    const fonts = [], fills = [], borders = [], looks = [];
    let part = '', now = {}, side = null;
    for (const m of xml.matchAll(/<(\/?)(?:\w+:)?(\w+)((?:[^>"']|"[^"]*"|'[^']*')*?)(\/?)>/g)) {
      const close = m[1], tag = m[2];
      if (/^(fonts|fills|borders|cellXfs|cellStyleXfs|dxfs)$/.test(tag)) { part = close || m[4] ? '' : tag; continue; }
      if (close || !part) continue;
      const a = attrs(m[3]);
      if (part === 'fonts') {
        if (tag === 'font') fonts.push(now = {});
        else if (tag === 'b') now.bold = on(a);
        else if (tag === 'i') now.italic = on(a);
        else if (tag === 'u') now.underline = on(a);
        else if (tag === 'strike') now.strike = on(a);
        else if (tag === 'sz') now.size = parseFloat(a.val) || undefined;
        else if (tag === 'name') now.font = unescape(a.val || '');
        else if (tag === 'color') now.color = color(a, theme, palette);
      } else if (part === 'fills') {
        if (tag === 'fill') fills.push(now = {});
        else if (tag === 'patternFill') now.pattern = a.patternType;
        else if (tag === 'fgColor' && now.pattern && now.pattern !== 'none') now.fill = color(a, theme, palette);
        else if (tag === 'color' && !now.fill) now.fill = color(a, theme, palette); // a gradient's first colour
      } else if (part === 'borders') {
        if (tag === 'border') borders.push(now = {});
        else if (/^(left|right|top|bottom|start|end)$/.test(tag)) {
          side = { start: 'left', end: 'right' }[tag] || tag;
          if (a.style && a.style !== 'none') now[side] = { style: a.style, color: '#000000' };
        } else if (/^(diagonal|vertical|horizontal)$/.test(tag)) side = null;
        else if (tag === 'color' && side && now[side]) now[side].color = color(a, theme, palette) || '#000000';
      } else if (part === 'cellXfs') {
        if (tag === 'xf') looks.push(now = { ...fonts[a.fontId || 0], fill: fills[a.fillId || 0]?.fill, ...borders[a.borderId || 0] });
        else if (tag === 'alignment') {
          now.h = a.horizontal;
          now.v = a.vertical;
          now.wrap = a.wrapText === '1' || a.wrapText === 'true';
          now.indent = parseInt(a.indent, 10) || 0;
        }
      }
    }
    return looks;
  }

  /** The part files of each sheet, in tab order, from workbook.xml and its .rels. */
  function sheetPaths(workbookXml, relsXml) {
    const targets = {};
    for (const m of (relsXml || '').matchAll(/<(?:\w+:)?Relationship\b([^>]*)>/g)) {
      const a = attrs(m[1]);
      if (a.Target) targets[a.Id] = a.Target.startsWith('/') ? a.Target.slice(1) : 'xl/' + a.Target;
    }
    return [...(workbookXml || '').matchAll(/<(?:\w+:)?sheet\s([^>]*)>/g)].map((m) => {
      const a = attrs(m[1]);
      return targets[a['r:id'] ?? Object.entries(a).find(([k]) => k.endsWith(':id'))?.[1]];
    });
  }

  /**
   * The sheet's own settings, and [cell](row, column, style, formula) for every cell up to [maxRows]:
   * formula only when the file has no stored result for it.
   */
  function scan(xml, maxRows, cell) {
    const start = xml.search(/<(?:\w+:)?sheetData\b/);
    const head = start < 0 ? xml : xml.slice(0, start);
    const pane = attrs(/<(?:\w+:)?pane\b([^>]*)>/.exec(head)?.[1] ?? '');
    const view = attrs(/<(?:\w+:)?sheetView\b([^>]*)>/.exec(head)?.[1] ?? '');
    const format = attrs(/<(?:\w+:)?sheetFormatPr\b([^>]*)>/.exec(head)?.[1] ?? '');
    const frozen = /^frozen/.test(pane.state || '');
    const top = view.topLeftCell && at(view.topLeftCell);
    if (start >= 0) {
      const tags = /<(?:\w+:)?(row|c|sheetData)\b([^>]*)>/g;
      tags.lastIndex = start;
      let r = -1, c = -1;
      for (let m; (m = tags.exec(xml));) {
        if (m[1] === 'sheetData') continue;
        const ref = /\br="([^"]*)"/.exec(m[2])?.[1];
        if (m[1] === 'row') {
          r = ref ? parseInt(ref, 10) - 1 : r + 1;
          c = -1;
          if (r >= maxRows) break;
          continue;
        }
        const pos = ref && at(ref);
        c = pos ? pos.c : c + 1;
        const style = /\bs="(\d+)"/.exec(m[2]);
        let formula;
        if (!m[2].endsWith('/') && /^\s*<(?:\w+:)?f\b/.test(xml.slice(tags.lastIndex, tags.lastIndex + 12)) && !/\bt="str"/.test(m[2])) {
          const end = xml.indexOf('</', xml.indexOf('</', tags.lastIndex) + 2);
          const inner = xml.slice(tags.lastIndex, /<(?:\w+:)?v>[^<]/.test(xml.slice(tags.lastIndex, end)) ? tags.lastIndex : end);
          if (inner) formula = '=' + unescape(/>([^<]*)</.exec(inner)?.[1] ?? '');
        }
        if (style || formula) cell(r, c, style ? +style[1] : 0, formula);
      }
    }
    return {
      // Rows and columns above and left of the frozen part when the file was saved scrolled are not cut off here.
      frozenRows: frozen ? (parseInt(pane.ySplit, 10) || 0) + (top ? top.r : 0) : 0,
      frozenCols: frozen ? (parseInt(pane.xSplit, 10) || 0) + (top ? top.c : 0) : 0,
      gridLines: view.showGridLines !== '0' && view.showGridLines !== 'false',
      colWidth: parseFloat(format.defaultColWidth) || null,
      rowHeight: parseFloat(format.defaultRowHeight) || null,
      drawing: /<(?:\w+:)?drawing\b/.test(xml.slice(-20000)),
    };
  }

  /** "AB12" as zero-based { r, c }. */
  function at(ref) {
    const m = /^\$?([A-Z]{1,3})\$?(\d+)$/.exec(ref);
    if (!m) return null;
    return { r: parseInt(m[2], 10) - 1, c: [...m[1]].reduce((n, ch) => n * 26 + ch.charCodeAt(0) - 64, 0) - 1 };
  }

  function colName(c) {
    let s = '';
    for (let n = c + 1; n > 0; n = Math.floor((n - 1) / 26)) s = String.fromCharCode(65 + (n - 1) % 26) + s;
    return s;
  }

  /** Lines [text] takes in [width] px at [px] font size, by rough glyph widths (Hangul and CJK a full em, the rest about half). */
  function lineCount(text, width, px) {
    let lines = 0;
    for (const part of String(text).split('\n')) {
      let used = 0;
      for (const ch of part) used += ch.codePointAt(0) > 0x1100 ? px * 0.93 : px * 0.55;
      lines += Math.max(1, Math.ceil(used / Math.max(width, px)));
    }
    return lines;
  }

  /** Index of the last edge at or before [x] in ascending [edges]. */
  function find(edges, x) {
    let lo = 0, hi = edges.length - 2;
    while (lo < hi) {
      const mid = (lo + hi + 1) >> 1;
      if (edges[mid] <= x) lo = mid; else hi = mid - 1;
    }
    return lo;
  }

  /** Text colour a number format gives [value]: [Red] and the like in the section that applies. */
  function formatColor(format, value) {
    const sections = String(format).split(';');
    const s = value < 0 && sections.length > 1 ? sections[1] : value === 0 && sections.length > 2 ? sections[2] : sections[0];
    const name = /\[(red|blue|green|magenta|cyan|yellow|white|black|빨강|파랑|녹색)\]/i.exec(s)?.[1].toLowerCase();
    return name ? { green: '#008000', '빨강': 'red', '파랑': 'blue', '녹색': '#008000' }[name] || name : null;
  }

  /** [format] with characters SheetJS refuses (₩, 년 without quotes…) marked as plain text. */
  function plainFormat(format) {
    return String(format).replace(/"[^"]*"|\[[^\]]*\]|\\[\s\S]|[_*][\s\S]|[^\x00-\x7f€]/g, (m) => (m.length === 1 ? '\\' + m : m));
  }

  root.Sheet = { kind, styles, sheetPaths, scan, colName, lineCount, find, formatColor, plainFormat };
})(globalThis);
