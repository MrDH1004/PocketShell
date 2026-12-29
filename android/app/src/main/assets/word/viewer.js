// Word documents, top to bottom (DocViewerActivity), drawn by docx-preview.
// State goes to the app as the page title: doc:ready, doc:error:locked, doc:error:broken.
// No page number: only Word knows its page breaks, the ones stored in the file can be old or missing.
import { plain, fixSymbols } from '../common/symbols.js';

const tell = (state) => { document.title = 'doc:' + state; };
const pages = document.getElementById('pages');

async function show(bytes) {
  const box = document.createElement('div');
  await docx.renderAsync(bytes, box, document.getElementById('styles'), {
    inWrapper: false,
    ignoreLastRenderedPageBreak: false,
    renderAltChunks: false, // HTML parts of the document
  });
  // Links to elsewhere are dropped; the ones inside the document stay.
  for (const a of box.querySelectorAll('a')) if (!a.getAttribute('href')?.startsWith('#')) a.removeAttribute('href');
  for (const img of box.querySelectorAll('img')) {
    const lost = () => { img.classList.add('lost'); img.alt = '표시할 수 없는 그림'; }; // EMF, WMF
    if (img.complete && !img.naturalWidth) lost(); else img.onerror = lost;
  }
  fixSymbols(box);
  for (const style of document.querySelectorAll('#styles style')) style.textContent = plain(style.textContent); // list bullets
  pages.append(...box.childNodes);
}

/** Lay out at the paper's width; the WebView zooms out until that fits the screen. */
function fit() {
  const width = Math.ceil(Math.max(...[...pages.children].map((p) => p.offsetWidth)));
  document.querySelector('meta[name=viewport]').content = 'width=' + width + ', maximum-scale=5';
}

async function open() {
  const bytes = new Uint8Array(await (await fetch('document')).arrayBuffer());
  if (bytes[0] === 0xd0 && bytes[1] === 0xcf) return tell('error:locked'); // a .docx with a password is wrapped in a CFB file
  if (bytes[0] !== 0x50 || bytes[1] !== 0x4b) return tell('error:broken');
  await show(bytes);
  fit();
  tell('ready');
}

open().catch((e) => {
  console.error(e);
  tell('error:broken');
});
