// PowerPoint slides, top to bottom (DocViewerActivity), drawn by pptx-renderer. Only slides near the screen are kept.
// State goes to the app as the page title: doc:page:<n>:<count>, doc:error:locked, doc:error:broken.
import { PptxViewer, RECOMMENDED_ZIP_LIMITS, parseZipLazyMedia, buildPresentation } from './pptx-renderer.js';
import { fixSymbols } from '../common/symbols.js';

const tell = (state) => { document.title = 'doc:' + state; };
window.open = () => null; // a slide's links lead nowhere here

function show(viewer) {
  const count = viewer.slideCount;
  if (!count) return tell('error:broken');
  const width = viewer.slideWidth, height = viewer.slideHeight;
  const handles = new Map();

  const draw = (slide) => {
    if (handles.has(slide)) return;
    const box = document.createElement('div');
    slide.replaceChildren(box);
    try {
      handles.set(slide, viewer.renderSlideToContainer(Number(slide.dataset.index), box, slide.clientWidth / width));
      fixSymbols(box);
      // Links lead nowhere here.
      for (const a of box.querySelectorAll('a')) a.removeAttribute('href');
    } catch (e) {
      console.error('slide ' + slide.dataset.index, e);
      slide.classList.add('failed');
    }
  };
  const drop = (slide) => {
    handles.get(slide)?.dispose();
    handles.delete(slide);
    slide.replaceChildren();
  };
  const near = new IntersectionObserver((entries) => {
    for (const e of entries) (e.isIntersecting ? draw : drop)(e.target);
  }, { rootMargin: '100% 0px' });

  const slides = Array.from({ length: count }, (_, i) => {
    const slide = document.createElement('div');
    slide.className = 'slide';
    slide.dataset.index = i;
    slide.style.aspectRatio = width + ' / ' + height;
    document.body.append(slide);
    near.observe(slide);
    return slide;
  });

  // Several slides fit on the screen: the one looked at moves from the top edge at the start to the bottom edge at the end.
  const report = () => {
    const view = visualViewport, room = document.documentElement.scrollHeight - view.height;
    const part = room > 0 ? Math.min(1, Math.max(0, view.pageTop / room)) : 0;
    const line = view.offsetTop + view.height * part;
    const at = slides.findIndex((s) => s.getBoundingClientRect().bottom >= line);
    tell('page:' + (at < 0 ? count : at + 1) + ':' + count);
  };
  addEventListener('scroll', report, { passive: true });
  visualViewport.addEventListener('scroll', report);
  visualViewport.addEventListener('resize', report);
  let drawnWidth = innerWidth;
  addEventListener('resize', () => { // the phone was turned
    if (document.documentElement.clientWidth === drawnWidth) return;
    drawnWidth = document.documentElement.clientWidth;
    for (const slide of [...handles.keys()]) { drop(slide); draw(slide); }
    report();
  });
  report();
}

async function open() {
  const bytes = await (await fetch('document')).arrayBuffer();
  const head = new Uint8Array(bytes, 0, Math.min(2, bytes.byteLength));
  if (head[0] === 0xd0 && head[1] === 0xcf) return tell('error:locked'); // a .pptx with a password is wrapped in a CFB file
  if (head[0] !== 0x50 || head[1] !== 0x4b) return tell('error:broken');
  const viewer = new PptxViewer(document.createElement('div'), { externalMedia: 'block', pdfjs: false });
  viewer.load(buildPresentation(await parseZipLazyMedia(bytes, RECOMMENDED_ZIP_LIMITS), { lazySlides: true }));
  show(viewer);
}

open().catch((e) => {
  console.error(e);
  tell('error:broken');
});
