// Social kartice iz HTML predloška (vlastiti headless Playwright), komprimirane kroz sharp:
//   site/public/og/{default,docs,compare,examples,press}.png  1200 × 630 (og:image)
//   brand/github-social-preview.png                           1280 × 640 (GitHub → Settings → Social preview)
//   brand/readme-banner.png                                   1280 × 400 (zaglavlje README-a, prikaz na 640)
//
//   node scripts/social-cards.mjs
//
// Izgled: tamni ekran GUI-ja (--scr), znak i riječ „spaas“, naslov u Barlow Condensed, jedan pravi screenshot
// iz demo klastera odrezan uz desni rub. Bez gradijenata i ukrasa; boje samo iz tokena.
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import sharp from 'sharp';
import { SUBTITLE, TAGLINE } from '../src/data/site.ts';

const SITE = join(dirname(fileURLToPath(import.meta.url)), '..');
const REPO = join(SITE, '..');
const C = { scr: '#16202b', scr2: '#2c3b4c', scrtx: '#d5dee7', scrmu: '#7d8fa3', or: '#ff5b1f', ink: '#1b232d' };

// Fontovi i slike kao data: URI (stranica iz setContent ne smije čitati file://).
const dataUri = (file, type) => `data:${type};base64,${readFileSync(file).toString('base64')}`;
const font = (pkg, file) => dataUri(join(SITE, 'node_modules/@fontsource', pkg, 'files', file), 'font/woff2');
const logo = readFileSync(join(REPO, 'brand/logo/horizontal-dark.svg'), 'utf8').replace(/<title>.*?<\/title>/, '');
const shot = (id) => dataUri(join(SITE, 'src/assets/screens', `${id}.png`), 'image/png');

/** Kartice: kicker (mala oznaka iznad naslova), naslov, podnaslov, screenshot. */
export const CARDS = [
	{ out: 'site/public/og/default.png', w: 1200, h: 630, title: TAGLINE, sub: SUBTITLE, screen: 'topology' },
	{ out: 'site/public/og/docs.png', w: 1200, h: 630, kicker: 'Docs', title: 'Install, run, recover.', sub: 'Every step, with screenshots from a real cluster.', screen: 'services' },
	{ out: 'site/public/og/compare.png', w: 1200, h: 630, kicker: 'Compared', title: 'spaas next to the tools you know.', sub: 'Kubernetes, Coolify, Dokploy, Dokku, CapRover, Portainer. Sources on every row.', screen: 'deploy-diff' },
	{ out: 'site/public/og/examples.png', w: 1200, h: 630, kicker: 'Examples', title: 'From compose.yml to a running service.', sub: 'Real setups you can copy into your cluster repository.', screen: 'service-detail' },
	{ out: 'site/public/og/press.png', w: 1200, h: 630, kicker: 'Press kit', title: 'Logos, screenshots, facts.', sub: 'One download, Apache-2.0, no sign-up.', screen: 'backups' },
	{ out: 'brand/github-social-preview.png', w: 1280, h: 640, title: TAGLINE, sub: SUBTITLE, screen: 'topology' },
	{ out: 'brand/readme-banner.png', w: 1280, h: 400, banner: true, title: TAGLINE, sub: SUBTITLE, screen: 'topology' },
];

const esc = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;');

export function cardHtml(c) {
	const pad = c.banner ? 56 : 72;
	const titleSize = c.banner ? 50 : c.title.length > 40 ? 68 : 76;
	return `<!doctype html><meta charset="utf-8"><style>
@font-face { font-family: Barlow; font-weight: 700; src: url(${font('barlow-condensed', 'barlow-condensed-latin-700-normal.woff2')}); }
@font-face { font-family: Mono; font-weight: 400; src: url(${font('jetbrains-mono', 'jetbrains-mono-latin-400-normal.woff2')}); }
@font-face { font-family: Mono; font-weight: 600; src: url(${font('jetbrains-mono', 'jetbrains-mono-latin-600-normal.woff2')}); }
* { margin: 0; box-sizing: border-box; }
html, body { width: ${c.w}px; height: ${c.h}px; overflow: hidden; background: ${C.scr}; color: ${C.scrtx}; }
body { position: relative; font-family: Mono, monospace; }
.text { position: absolute; left: ${pad}px; top: ${pad}px; bottom: ${pad}px; width: ${c.banner ? 640 : Math.round(c.w * 0.5)}px;
  display: flex; flex-direction: column; }
.logo svg { height: ${c.banner ? 52 : 60}px; width: auto; display: block; }
.kicker { margin-top: auto; font-size: 18px; font-weight: 600; letter-spacing: .12em; text-transform: uppercase; color: ${C.or}; }
h1 { ${c.kicker ? 'margin-top: 14px' : 'margin-top: auto'}; font-family: Barlow, sans-serif; font-weight: 700; font-size: ${titleSize}px;
  line-height: .98; letter-spacing: -.005em; color: #fbfcfd; text-wrap: balance; }
p { margin-top: ${c.banner ? 14 : 22}px; font-size: ${c.banner ? 18 : 21}px; line-height: 1.45; color: ${C.scrmu}; max-width: 30em; }
.rule { position: absolute; left: 0; top: 0; width: 8px; height: 100%; background: ${C.or}; }
.screen { position: absolute; left: ${c.banner ? 760 : Math.round(c.w * 0.6)}px; top: ${c.banner ? 56 : 92}px;
  width: ${c.banner ? 900 : 860}px; bottom: -1px; border: 1px solid ${C.scr2}; border-radius: 6px 0 0 0; overflow: hidden; background: #dde1e5; }
.bar { height: 26px; background: ${C.ink}; border-bottom: 1px solid ${C.scr2}; display: flex; gap: 7px; align-items: center; padding-left: 12px; }
.bar i { width: 9px; height: 9px; border-radius: 2px; background: ${C.scr2}; }
.bar i:first-child { background: ${C.or}; }
.screen img { display: block; width: 100%; }
</style>
<div class="rule"></div>
<div class="text">
  <div class="logo">${logo}</div>
  ${c.kicker ? `<div class="kicker">${esc(c.kicker)}</div>` : ''}
  <h1>${esc(c.title)}</h1>
  <p>${esc(c.sub)}</p>
</div>
<div class="screen"><div class="bar"><i></i><i></i><i></i></div><img src="${shot(c.screen)}" alt=""></div>`;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	const { chromium } = await import('playwright');
	const browser = await chromium.launch();
	const page = await browser.newPage({ deviceScaleFactor: 1 });
	for (const c of CARDS) {
		await page.setViewportSize({ width: c.w, height: c.h });
		await page.setContent(cardHtml(c), { waitUntil: 'load' });
		await page.evaluate(async () => {
			await document.fonts.ready;
			await Promise.all([...document.images].map((i) => i.decode()));
		});
		const raw = await page.screenshot({ type: 'png' });
		const png = await sharp(raw).png({ palette: true, quality: 90, effort: 10, compressionLevel: 9 }).toBuffer();
		const out = join(REPO, c.out);
		mkdirSync(dirname(out), { recursive: true });
		writeFileSync(out, png);
		console.log(`${c.out}: ${c.w}×${c.h}, ${Math.round(png.length / 1024)} KB`);
	}
	await browser.close();
}
