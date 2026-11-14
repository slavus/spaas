// Gradi logotipe spaas (SVG, tekst pretvoren u putanje), izvozi PNG ikone i favicon.ico,
// te brand/preview.html + brand/preview.png za vizualnu provjeru.
//
//   cd brand && npm ci && npm run export
//
// Fontovi: @fontsource paketi iz controller/src/main/webui/node_modules (npm ci u webui).
// Preglednik: Chromium headless shell iz ~/.cache/ms-playwright (ili PLAYWRIGHT_CHROMIUM).
import { readFileSync, writeFileSync, mkdirSync, existsSync, readdirSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { homedir } from 'node:os';
import { fileURLToPath } from 'node:url';
import opentype from 'opentype.js';
import { chromium } from 'playwright-core';

const brand = join(dirname(fileURLToPath(import.meta.url)), '..');
const fontsource = join(brand, '..', 'controller', 'src', 'main', 'webui', 'node_modules', '@fontsource');

// Paleta (controller/src/main/webui/src/lib/styles/tokens.css)
const C = { ink: '#1b232d', white: '#fbfcfd', mu: '#66717e', or: '#ff5b1f', scr: '#16202b', scrtx: '#d5dee7', scrmu: '#7d8fa3', scr2: '#2c3b4c', bg: '#dde1e5' };

// ---------- znak (mreža 64 × 64) ----------
// Narančasti edge u sredini, tri noda spojena linijama (WireGuard zvijezda iz topologije).
// Sve koordinate su parne, pa je znak oštar i na 32 px.
function markBody(node, edge) {
  return [
    `<g stroke="${node}" stroke-width="4" stroke-linecap="butt" fill="none">`,
    `<path d="M10 10 32 32 54 10M32 32V54"/>`,
    `</g>`,
    `<rect x="4" y="4" width="12" height="12" rx="2" fill="${node}"/>`,
    `<rect x="48" y="4" width="12" height="12" rx="2" fill="${node}"/>`,
    `<rect x="26" y="48" width="12" height="12" rx="2" fill="${node}"/>`,
    `<rect x="22" y="22" width="20" height="20" rx="3" fill="${edge}"/>`
  ].join('');
}

const svg = (w, h, title, body) =>
  `<svg xmlns="http://www.w3.org/2000/svg" width="${w}" height="${h}" viewBox="0 0 ${w} ${h}" role="img">` +
  `<title>${title}</title>${body}</svg>\n`;

// ---------- tekst u putanje ----------
const font = (pkg, file) => {
  const b = readFileSync(join(fontsource, pkg, 'files', file));
  return opentype.parse(b.buffer.slice(b.byteOffset, b.byteOffset + b.byteLength));
};
const barlow = font('barlow-condensed', 'barlow-condensed-latin-700-normal.woff');
const mono = font('jetbrains-mono', 'jetbrains-mono-latin-500-normal.woff');

const r = (n) => Math.round(n * 100) / 100;
// Putanja teksta s baznom linijom na y, lijevi rub (crni piksel) na x; tracking u em.
function textPath(f, text, x, y, size, tracking = 0) {
  const scale = size / f.unitsPerEm;
  const glyphs = f.stringToGlyphs(text);
  let pen = 0;
  const parts = [];
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
  glyphs.forEach((g, i) => {
    const p = g.getPath(pen, 0, size);
    const bb = p.getBoundingBox();
    if (bb.x2 > bb.x1) { minX = Math.min(minX, bb.x1); maxX = Math.max(maxX, bb.x2); minY = Math.min(minY, bb.y1); maxY = Math.max(maxY, bb.y2); }
    parts.push(p);
    const kern = i < glyphs.length - 1 ? f.getKerningValue(g, glyphs[i + 1]) : 0;
    pen += (g.advanceWidth + kern) * scale + tracking * size;
  });
  const dx = x - minX;
  const d = parts.map((p) => p.commands.map((c) => {
    const pt = (px, py) => `${r(px + dx)} ${r(py + y)}`;
    switch (c.type) {
      case 'M': return `M${pt(c.x, c.y)}`;
      case 'L': return `L${pt(c.x, c.y)}`;
      case 'Q': return `Q${pt(c.x1, c.y1)} ${pt(c.x, c.y)}`;
      case 'C': return `C${pt(c.x1, c.y1)} ${pt(c.x2, c.y2)} ${pt(c.x, c.y)}`;
      default: return 'Z';
    }
  }).join('')).join('');
  return { d, width: maxX - minX, top: minY + y, bottom: maxY + y };
}

// ---------- kompozicije ----------
// Horizontalni: znak 64, razmak 18, „spaas“ uz znak, „SIMPLE PAAS“ ispod.
function horizontal(word, sub, node, edge, title) {
  const word0 = textPath(barlow, 'spaas', 0, 0, 60);
  const xh = -word0.top; // visina malih slova (spaas nema uzlaznih poteza)
  // x-visina 26 (y 10–36); silazni potez slova p završava iznad podnaslova
  const size = 60 * (26 / xh);
  const w = textPath(barlow, 'spaas', 82, 36, size);
  const s = textPath(mono, 'SIMPLE PAAS', 83, 58, 9.5, 0.12);
  const width = Math.ceil(Math.max(w.width + 82, s.width + 83) + 2);
  return svg(width, 64, title,
    `<g transform="translate(0 0)">${markBody(node, edge)}</g>` +
    `<path fill="${word}" d="${w.d}"/><path fill="${sub}" d="${s.d}"/>`);
}

function stacked(word, sub, node, edge, title) {
  const w0 = textPath(barlow, 'spaas', 0, 0, 60);
  const size = 60 * (36 / -w0.top);
  const probe = textPath(barlow, 'spaas', 0, 0, size);
  const sprobe = textPath(mono, 'SIMPLE PAAS', 0, 0, 10, 0.12);
  const width = Math.ceil(Math.max(probe.width, sprobe.width, 88)) + 8;
  const w = textPath(barlow, 'spaas', (width - probe.width) / 2, 116, size);
  const s = textPath(mono, 'SIMPLE PAAS', (width - sprobe.width) / 2, 142, 10, 0.12);
  const mx = r((width - 64) / 2);
  return svg(width, 148, title,
    `<g transform="translate(${mx} 4)">${markBody(node, edge)}</g>` +
    `<path fill="${word}" d="${w.d}"/><path fill="${sub}" d="${s.d}"/>`);
}

// Favicon na mreži 16 × 16: bez linija (na 16 px se rasplinu), samo kvadrati na cijelim pikselima.
// Obrub od 1 px u --scr2 odvaja pločicu od tamnih kartica preglednika (#16202b).
const favicon = svg(16, 16, 'spaas',
  `<rect x=".5" y=".5" width="15" height="15" rx="2.5" fill="${C.ink}" stroke="${C.scr2}"/>` +
  `<rect x="1" y="1" width="4" height="4" rx="1" fill="${C.scrtx}"/>` +
  `<rect x="11" y="1" width="4" height="4" rx="1" fill="${C.scrtx}"/>` +
  `<rect x="6" y="12" width="4" height="3" rx="1" fill="${C.scrtx}"/>` +
  `<rect x="5" y="5" width="6" height="6" rx="1" fill="${C.or}"/>`);

// Ikona aplikacije (48 px i više): znak na tamnoj podlozi.
const appIcon = svg(64, 64, 'spaas',
  `<rect width="64" height="64" rx="12" fill="${C.ink}"/>` +
  `<g transform="translate(8 8) scale(.75)">${markBody(C.scrtx, C.or)}</g>`);

const logos = {
  mark: svg(64, 64, 'spaas', markBody(C.ink, C.or)),
  'mark-dark': svg(64, 64, 'spaas', markBody(C.scrtx, C.or)),
  'mark-mono-black': svg(64, 64, 'spaas', markBody(C.ink, C.ink)),
  'mark-mono-white': svg(64, 64, 'spaas', markBody(C.white, C.white)),
  horizontal: horizontal(C.ink, C.mu, C.ink, C.or, 'spaas — simple PaaS'),
  'horizontal-dark': horizontal(C.scrtx, C.scrmu, C.scrtx, C.or, 'spaas — simple PaaS'),
  stacked: stacked(C.ink, C.mu, C.ink, C.or, 'spaas — simple PaaS'),
  'stacked-dark': stacked(C.scrtx, C.scrmu, C.scrtx, C.or, 'spaas — simple PaaS')
};

mkdirSync(join(brand, 'logo'), { recursive: true });
mkdirSync(join(brand, 'favicon'), { recursive: true });
mkdirSync(join(brand, 'export', 'png'), { recursive: true });
for (const [n, s] of Object.entries(logos)) writeFileSync(join(brand, 'logo', `${n}.svg`), s);
writeFileSync(join(brand, 'favicon', 'favicon.svg'), favicon);
writeFileSync(join(brand, 'favicon', 'app-icon.svg'), appIcon);

// ---------- rasterizacija ----------
function chromiumPath() {
  if (process.env.PLAYWRIGHT_CHROMIUM) return process.env.PLAYWRIGHT_CHROMIUM;
  const cache = join(homedir(), '.cache', 'ms-playwright');
  const dirs = existsSync(cache) ? readdirSync(cache).filter((d) => d.startsWith('chromium_headless_shell-')).sort().reverse() : [];
  for (const d of dirs) {
    const exe = join(cache, d, 'chrome-headless-shell-linux64', 'chrome-headless-shell');
    if (existsSync(exe)) return exe;
  }
  return undefined; // zadani preglednik playwright-corea
}

const browser = await chromium.launch({ executablePath: chromiumPath() });
const page = await browser.newPage({ deviceScaleFactor: 1 });

async function rasterize(svgText, size) {
  await page.setViewportSize({ width: size, height: size });
  const uri = `data:image/svg+xml;base64,${Buffer.from(svgText).toString('base64')}`;
  await page.setContent(`<style>html,body{margin:0;background:transparent}img{display:block}</style><img src="${uri}" width="${size}" height="${size}">`);
  await page.locator('img').evaluate((i) => i.decode());
  return page.screenshot({ omitBackground: true, clip: { x: 0, y: 0, width: size, height: size } });
}

const pngs = {};
for (const s of [16, 32, 48, 180, 192, 512]) {
  pngs[s] = await rasterize(s <= 32 ? favicon : appIcon, s);
  writeFileSync(join(brand, 'export', 'png', `icon-${s}.png`), pngs[s]);
}

// favicon.ico: 16, 32, 48 kao PNG zapisi (podržano od Viste nadalje)
function ico(images) {
  const head = Buffer.alloc(6 + images.length * 16);
  head.writeUInt16LE(0, 0); head.writeUInt16LE(1, 2); head.writeUInt16LE(images.length, 4);
  let offset = head.length;
  images.forEach(([size, buf], i) => {
    const e = 6 + i * 16;
    head[e] = size % 256; head[e + 1] = size % 256; head[e + 2] = 0; head[e + 3] = 0;
    head.writeUInt16LE(1, e + 4); head.writeUInt16LE(32, e + 6);
    head.writeUInt32LE(buf.length, e + 8); head.writeUInt32LE(offset, e + 12);
    offset += buf.length;
  });
  return Buffer.concat([head, ...images.map(([, b]) => b)]);
}
writeFileSync(join(brand, 'export', 'favicon.ico'), ico([[16, pngs[16]], [32, pngs[32]], [48, pngs[48]]]));

// ---------- pregled ----------
const variants = [
  ['mark', 'light'], ['mark-dark', 'dark'], ['mark-mono-black', 'light'], ['mark-mono-white', 'dark'],
  ['horizontal', 'light'], ['horizontal-dark', 'dark'], ['stacked', 'light'], ['stacked-dark', 'dark']
];
const img = (file, h) => `<img src="${file}" style="height:${h}px;width:auto" alt="">`;
const row = (label, bg, cells) =>
  `<tr style="background:${bg}"><th style="color:${bg === C.scr ? C.scrmu : C.mu}">${label}</th>${cells.map((c) => `<td>${c}</td>`).join('')}</tr>`;
const sizes = [16, 32, 64, 256];
const preview = `<!doctype html><meta charset="utf-8"><title>spaas brand preview</title>
<style>body{margin:0;font:12px/1.4 monospace;background:${C.white}}table{border-collapse:collapse}
th{font-weight:500;text-align:left;padding:8px 12px;white-space:nowrap}td{padding:12px 16px;vertical-align:middle}
td img{image-rendering:auto}</style>
<table>
${row('favicon.svg', C.bg, sizes.map((s) => img('favicon/favicon.svg', s)))}
${row('favicon.svg', C.scr, sizes.map((s) => img('favicon/favicon.svg', s)))}
${row('app-icon.svg', C.white, sizes.map((s) => img('favicon/app-icon.svg', s)))}
${row('PNG 16/32/48/180', C.white, [16, 32, 48, 180].map((s) => img(`export/png/icon-${s}.png`, s)))}
${variants.map(([n, t]) => row(n, t === 'dark' ? C.scr : C.white, sizes.map((s) => img(`logo/${n}.svg`, n.startsWith('mark') ? s : Math.max(s, 24))))).join('\n')}
${variants.map(([n, t]) => row(n + ' / bg', t === 'dark' ? C.ink : C.bg, sizes.map((s) => img(`logo/${n}.svg`, n.startsWith('mark') ? s : Math.max(s, 24))))).join('\n')}
</table>
`;
writeFileSync(join(brand, 'preview.html'), preview);
await page.setViewportSize({ width: 1400, height: 800 });
await page.goto('file://' + join(brand, 'preview.html'));
await page.screenshot({ path: join(brand, 'preview.png'), fullPage: true });
await browser.close();
console.log('brand: logo/*.svg, favicon/*.svg, export/png/icon-*.png, export/favicon.ico, preview.png');
