// node --test android/app/src/test/js/sheet.test.js
const test = require('node:test');
const assert = require('node:assert/strict');
require('../../main/assets/excel/sheet.js');
const S = globalThis.Sheet;
const bytes = (...b) => new Uint8Array(b);

test('kind looks at the bytes, not the name', () => {
  assert.equal(S.kind(bytes(0x50, 0x4b, 3, 4)), 'zip');
  assert.equal(S.kind(bytes(0xd0, 0xcf, 0x11, 0xe0)), 'cfb');
  assert.equal(S.kind(bytes(0x09, 0x08, 0x10, 0, 0, 6, 5, 0, 0)), 'biff');
  assert.equal(S.kind(new TextEncoder().encode('\ufeff\r\n <html>')), 'text');
  assert.equal(S.kind(new TextEncoder().encode('이것은 엑셀이 아님')), null);
  assert.equal(S.kind(bytes()), null);
});

test('styles: fonts, theme and indexed colours, borders, alignment', () => {
  const theme = '<a:clrScheme name="x"><a:dk1><a:sysClr val="windowText" lastClr="000000"/></a:dk1><a:lt1><a:sysClr val="window" lastClr="FFFFFF"/></a:lt1>' +
    '<a:dk2><a:srgbClr val="111111"/></a:dk2><a:lt2><a:srgbClr val="222222"/></a:lt2><a:accent1><a:srgbClr val="4472C4"/></a:accent1></a:clrScheme>';
  const xml = '<styleSheet><fonts count="2"><font><sz val="11"/><name val="맑은 고딕"/></font><font><b/><i val="0"/><color theme="0"/></font></fonts>' +
    '<fills><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="solid"><fgColor theme="4" tint="0.5"/><bgColor indexed="64"/></patternFill></fill>' +
    '<fill><patternFill patternType="solid"><fgColor indexed="10"/></patternFill></fill></fills>' +
    '<borders><border><left/></border><border><left style="thin"><color rgb="FFFF0000"/></left><right/><bottom style="double"><color auto="1"/></bottom></border></borders>' +
    '<cellStyleXfs><xf fontId="1"/></cellStyleXfs>' +
    '<cellXfs><xf fontId="0" fillId="0" borderId="0"/><xf fontId="1" fillId="1" borderId="1"><alignment horizontal="center" vertical="top" wrapText="1"/></xf><xf fillId="2"/></cellXfs></styleSheet>';
  const [plain, look, red] = S.styles(xml, theme);
  assert.equal(plain.font, '맑은 고딕');
  assert.equal(plain.fill, undefined);
  assert.equal(look.bold, true);
  assert.equal(look.italic, false);
  assert.equal(look.color, '#ffffff'); // theme 0 is light 1
  assert.equal(look.fill, '#a2b9e2');
  assert.deepEqual(look.left, { style: 'thin', color: '#ff0000' });
  assert.equal(look.right, undefined);
  assert.deepEqual(look.bottom, { style: 'double', color: '#000000' });
  assert.deepEqual([look.h, look.v, look.wrap], ['center', 'top', true]);
  assert.equal(red.fill, '#ff0000');
});

test('styles: only a colour gets through as a colour', () => {
  const [look] = S.styles('<fills><fill><patternFill patternType="solid"><fgColor rgb="red;background:url(x)"/></patternFill></fill></fills><cellXfs><xf/></cellXfs>', '');
  assert.equal(look.fill, null);
});

test('scan: styles, cells without a reference, formulas without a stored value', () => {
  const xml = '<worksheet><sheetViews><sheetView showGridLines="0"><pane xSplit="1" ySplit="2" topLeftCell="B3" state="frozen"/></sheetView></sheetViews>' +
    '<sheetFormatPr defaultRowHeight="20"/><sheetData><row r="1"><c r="A1" s="3"><v>1</v></c><c s="4"/></row>' +
    '<row><c r="C2"><f>SUM(A1:B1)</f><v></v></c><c r="D2"><f>A1&lt;2</f></c><c r="E2"><f>A1</f><v>7</v></c><c r="F2" t="str"><f>""</f><v></v></c></row>' +
    '<row r="9"><c r="A9" s="1"/></row></sheetData><drawing r:id="rId1"/></worksheet>';
  const seen = [];
  const info = S.scan(xml, 5, (...a) => seen.push(a));
  assert.deepEqual(seen, [[0, 0, 3, undefined], [0, 1, 4, undefined], [1, 2, 0, '=SUM(A1:B1)'], [1, 3, 0, '=A1<2']]);
  assert.deepEqual([info.frozenRows, info.frozenCols, info.gridLines, info.rowHeight, info.drawing], [2, 1, false, 20, true]);
  assert.equal(S.scan('', 5, () => {}).frozenRows, 0);
});

test('sheetPaths follows the relationship ids', () => {
  const book = '<sheets><sheet name="a" sheetId="1" r:id="rId2"/><sheet name="b" sheetId="2" r:id="rId1"/></sheets>';
  const rels = '<Relationship Id="rId1" Target="worksheets/sheet1.xml"/><Relationship Id="rId2" Target="/xl/worksheets/sheet7.xml"/>';
  assert.deepEqual(S.sheetPaths(book, rels), ['xl/worksheets/sheet7.xml', 'xl/worksheets/sheet1.xml']);
});

test('small helpers', () => {
  assert.deepEqual([0, 25, 26, 701, 702].map(S.colName), ['A', 'Z', 'AA', 'ZZ', 'AAA']);
  assert.deepEqual([-5, 0, 9, 10, 25, 99].map((x) => S.find([0, 10, 10, 30], x)), [0, 0, 0, 2, 2, 2]);
  assert.equal(S.lineCount('한 줄\n두 줄', 200, 14), 2);
  assert.equal(S.lineCount('가'.repeat(20), 100, 14), 3);
  assert.equal(S.formatColor('#,##0;[Red]-#,##0', -1), 'red');
  assert.equal(S.formatColor('#,##0;[Red]-#,##0', 1), null);
  assert.equal(S.plainFormat('₩#,##0'), '\\₩#,##0');
  assert.equal(S.plainFormat('yyyy"년" m월 [$₩-412]0_₩'), 'yyyy"년" m\\월 [$₩-412]0_₩');
});
