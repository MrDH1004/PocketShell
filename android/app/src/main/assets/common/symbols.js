// Bullets and ticks written in the Wingdings and Symbol fonts, which phones lack, as ordinary characters (word, slides).
const WINGDINGS = { 0x46: '☞', 0x4a: '☺', 0x6c: '●', 0x6d: '○', 0x6e: '■', 0x6f: '□', 0x70: '□', 0x71: '❑', 0x72: '❒', 0x73: '⬧', 0x74: '⧫',
  0x75: '◆', 0x76: '❖', 0x77: '⬥', 0x9e: '·', 0x9f: '•', 0xa0: '▪', 0xa1: '○', 0xa7: '▪', 0xa8: '◻', 0xb7: '•', 0xd8: '➢', 0xdf: '←', 0xe0: '→',
  0xe1: '↑', 0xe2: '↓', 0xe8: '➔', 0xf0: '⇨', 0xfb: '✗', 0xfc: '✓', 0xfd: '☒', 0xfe: '☑' };

/** The private-use characters (U+F020 to U+F0FF) Office stores such symbols as. */
export const plain = (text) => text.replace(/[\uf020-\uf0ff]/g, (c) => WINGDINGS[c.charCodeAt(0) & 0xff] ?? c);

/** Every text under [root]: private-use characters, and any character set in Wingdings. */
export function fixSymbols(root) {
  const texts = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  while (texts.nextNode()) {
    const node = texts.currentNode;
    const wingdings = /wingdings/i.test(node.parentElement?.style.fontFamily ?? '');
    const text = wingdings ? node.data.replace(/[\x21-\xff]/g, (c) => WINGDINGS[c.charCodeAt(0)] ?? c) : node.data;
    const fixed = plain(text);
    if (fixed !== node.data) node.data = fixed;
  }
}
