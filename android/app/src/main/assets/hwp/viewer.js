// HWP / HWPX pages, top to bottom (DocViewerActivity). Each page is an SVG shown through <img>: a document's markup
// can run no script and load nothing from there. Only pages near the screen are kept.
// State goes to the app as the page title: doc:page:<n>:<count>, doc:error:locked, doc:error:broken.
import init, { HwpDocument } from './rhwp.js';

const tell = (state) => { document.title = 'doc:' + state; };

// rhwp lays text out with the widths of the fonts this WebView really has.
const ctx = document.createElement('canvas').getContext('2d');
let lastFont = '';
globalThis.measureTextWidth = (font, text) => {
  if (font !== lastFont) { ctx.font = font; lastFont = font; }
  return ctx.measureText(text).width;
};

function show(doc) {
  const count = doc.pageCount();
  const sizes = Array.from({ length: count }, (_, i) => JSON.parse(doc.getPageInfo(i)));
  const widest = Math.max(...sizes.map((s) => s.width));

  const draw = (page) => {
    if (page.firstChild) return;
    let svg;
    try {
      svg = doc.renderPageSvg(Number(page.dataset.index));
    } catch (e) {
      console.error('page ' + page.dataset.index, e);
      page.classList.add('failed');
      return;
    }
    const img = new Image();
    img.src = URL.createObjectURL(new Blob([svg], { type: 'image/svg+xml' }));
    page.append(img);
  };
  const drop = (page) => {
    const img = page.firstChild;
    if (!img) return;
    URL.revokeObjectURL(img.src);
    img.remove();
  };
  const near = new IntersectionObserver((entries) => {
    for (const e of entries) (e.isIntersecting ? draw : drop)(e.target);
  }, { rootMargin: '100% 0px' });

  const pages = sizes.map((s, i) => {
    const page = document.createElement('div');
    page.className = 'page';
    page.dataset.index = i;
    page.style.width = (100 * s.width / widest) + '%';
    page.style.aspectRatio = s.width + ' / ' + s.height;
    document.body.append(page);
    near.observe(page);
    return page;
  });

  // The page across the middle of the visible part (zoomed in, that is less than the window).
  const report = () => {
    const middle = visualViewport.offsetTop + visualViewport.height / 2;
    let lo = 0, hi = count - 1;
    while (lo < hi) {
      const mid = (lo + hi) >> 1;
      if (pages[mid].getBoundingClientRect().bottom < middle) lo = mid + 1; else hi = mid;
    }
    tell('page:' + (lo + 1) + ':' + count);
  };
  addEventListener('scroll', report, { passive: true });
  visualViewport.addEventListener('scroll', report);
  visualViewport.addEventListener('resize', report);
  report();
}

try {
  const [bytes] = await Promise.all([
    fetch('document').then((r) => r.arrayBuffer()),
    init({ module_or_path: 'rhwp_bg.wasm' }),
  ]);
  show(new HwpDocument(new Uint8Array(bytes)));
} catch (e) {
  console.error(e);
  tell(/비밀번호|암호|password|encrypt/i.test(String(e)) ? 'error:locked' : 'error:broken');
}
