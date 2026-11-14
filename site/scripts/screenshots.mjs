// Screenshotovi GUI-ja iz demo klastera Northwind (dev/demo, Task 4a) prema manifestu site/screenshots.yml.
// Vlastiti headless Playwright (Chromium), deviceScaleFactor 2; nikad dijeljeni MCP preglednik ni pravi klaster:
// DEMO_URL mora biti http://127.0.0.1:18080, a putovi u manifestu su relativni na njega.
//
//   node scripts/screenshots.mjs                 # svi zasloni (osim onih s requires: swarm)
//   node scripts/screenshots.mjs topology login  # samo navedeni id-evi
//   node scripts/screenshots.mjs --swarm         # samo zasloni koji traže Swarm (dev/demo/up.sh --swarm)
//   node scripts/screenshots.mjs --data          # samo src/data/screens.ts iz manifesta
//
// Manifest stavka: { id, path, viewport: { w, h }, theme: light|dark, alt, auth?: false, requires?: swarm,
//   clip?: { selector?, x?, y?, w, h, pad? }, actions?: [ { click | hover | fill: [sel, text] | press | waitFor |
//   scrollTo | wait (ms) | blur | mock: { url, json } } ] }
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';

const SITE = join(dirname(fileURLToPath(import.meta.url)), '..');
export const SCREENS_DIR = join(SITE, 'src/assets/screens');
export const DEMO_ORIGIN = 'http://127.0.0.1:18080';
export const SCALE = 2;
const ACTIONS = ['click', 'hover', 'fill', 'press', 'waitFor', 'scrollTo', 'wait', 'blur', 'mock'];

/** Samo demo klaster (dev/demo, port 18080 na loopbacku); sve drugo je možda pravi klaster s pravim podacima. */
export function assertDemoUrl(url) {
	let u;
	try {
		u = new URL(url);
	} catch {
		throw new Error(`DEMO_URL ${url}: nije URL demo klastera`);
	}
	if (u.origin !== DEMO_ORIGIN) throw new Error(`DEMO_URL ${url}: screenshotovi samo iz demo klastera (${DEMO_ORIGIN})`);
	return u.origin;
}

/** Učitava i provjerava manifest (datoteka ili već parsirani popis). */
export function loadManifest(file, list = parse(readFileSync(file, 'utf8')).screens) {
	const seen = new Set();
	for (const s of list) {
		const where = `screenshots.yml: ${s.id ?? '?'}`;
		if (!/^[a-z0-9-]+$/.test(s.id ?? '')) throw new Error(`${where}: id`);
		if (seen.has(s.id)) throw new Error(`${where}: id se ponavlja`);
		seen.add(s.id);
		if (typeof s.path !== 'string' || !/^\/(?!\/)/.test(s.path)) throw new Error(`${where}: path mora počinjati s /`);
		if (JSON.stringify(s).includes('://')) throw new Error(`${where}: apsolutni URL-ovi nisu dopušteni (samo demo)`);
		if (!(s.viewport?.w > 0 && s.viewport?.h > 0)) throw new Error(`${where}: viewport`);
		if (!['light', 'dark'].includes(s.theme)) throw new Error(`${where}: theme light|dark`);
		if (typeof s.alt !== 'string' || !s.alt.trim()) throw new Error(`${where}: alt`);
		if (s.clip && !(s.clip.w > 0 && s.clip.h > 0)) throw new Error(`${where}: clip.w i clip.h`);
		for (const a of s.actions ?? []) {
			const keys = Object.keys(a);
			if (keys.length !== 1 || !ACTIONS.includes(keys[0])) throw new Error(`${where}: akcija ${JSON.stringify(a)}`);
		}
	}
	return list;
}

/** Veličina u CSS pikselima (clip ili viewport). */
export function cssSize(s) {
	return s.clip ? { width: s.clip.w, height: s.clip.h } : { width: s.viewport.w, height: s.viewport.h };
}

export function expectedPngSize(s) {
	const { width, height } = cssSize(s);
	return { width: width * SCALE, height: height * SCALE };
}

/** Širina i visina iz IHDR-a PNG-a. */
export function pngSize(buf) {
	if (buf.readUInt32BE(0) !== 0x89504e47) throw new Error('nije PNG');
	return { width: buf.readUInt32BE(16), height: buf.readUInt32BE(20) };
}

const camel = (id) => id.replace(/-(\w)/g, (_, c) => c.toUpperCase());

/** Sadržaj src/data/screens.ts (generiran; ne uređuje se ručno). */
export function screensModule(list) {
	const lines = [
		'// Generirano iz site/screenshots.yml (node scripts/screenshots.mjs --data); ne uređivati ručno.',
		"import type { ImageMetadata } from 'astro';",
		...list.map((s) => `import ${camel(s.id)} from '../assets/screens/${s.id}.png';`),
		'',
		"export const screens: Record<string, { src: ImageMetadata; alt: string; width: number; height: number; theme: 'light' | 'dark' }> = {",
		...list.map((s) => {
			const { width, height } = cssSize(s);
			return `\t'${s.id}': { src: ${camel(s.id)}, alt: ${JSON.stringify(s.alt.trim())}, width: ${width}, height: ${height}, theme: '${s.theme}' },`;
		}),
		'};',
		'',
	];
	return lines.join('\n');
}

/** id → { path } za sync-guide (`![alt](screen:<id>)`). */
export function screenPaths(list) {
	return Object.fromEntries(list.map((s) => [s.id, { path: join(SCREENS_DIR, `${s.id}.png`), alt: s.alt }]));
}

// ------------------------------------------------------------------------------------------------- snimanje

/** Mirni zasloni: bez kursora, animacija i vremena koje se mijenja („sync prije N s“). */
const STILL_CSS = `
*, *::before, *::after { transition: none !important; animation: none !important; caret-color: transparent !important; }
[data-testid="gitst"] span { visibility: hidden !important; }
`;

function demoPassword() {
	if (process.env.DEMO_PASSWORD) return process.env.DEMO_PASSWORD;
	const creds = join(SITE, '../dev/demo/seed/credentials.txt');
	const m = existsSync(creds) && readFileSync(creds, 'utf8').match(/^demo (\S+)$/m);
	if (!m) throw new Error('nema lozinke demo računa: pokreni dev/demo/up.sh (ili postavi DEMO_PASSWORD)');
	return m[1];
}

/** SvelteKit SPA: poslužitelj daje samo `/`, pa se ostali putovi otvaraju klikom na poveznicu (klijentski router). */
async function navigate(page, origin, path) {
	await page.goto(origin + '/');
	await page.waitForLoadState('networkidle');
	if (path === '/') return;
	await page.evaluate((p) => {
		const a = document.createElement('a');
		a.href = p;
		document.body.append(a);
		a.click();
		a.remove();
	}, path);
	await page.waitForURL((u) => u.pathname + u.search + u.hash === path || u.pathname === path.split(/[?#]/)[0]);
}

async function settle(page) {
	await page.waitForLoadState('networkidle');
	await page.evaluate(() => document.fonts.ready);
	// ništa što se još učitava
	await page.waitForFunction(() => !document.querySelector('[aria-busy="true"], .spinner, .loading'), null, { timeout: 15000 });
	await page.waitForTimeout(400);
}

async function runAction(page, a) {
	const [k, v] = Object.entries(a)[0];
	if (k === 'click') await page.locator(v).first().click();
	else if (k === 'hover') await page.locator(v).first().hover();
	else if (k === 'fill') await page.locator(v[0]).first().fill(v[1]);
	else if (k === 'press') await page.keyboard.press(v);
	else if (k === 'waitFor') await page.locator(v).first().waitFor({ state: 'visible', timeout: 20000 });
	else if (k === 'scrollTo') {
		// element pri vrhu, uz malo zraka iznad
		await page.locator(v).first().evaluate((el) => {
			el.scrollIntoView({ block: 'start' });
			window.scrollBy(0, -32);
		});
	}
	else if (k === 'wait') await page.waitForTimeout(v);
	else if (k === 'blur') await page.evaluate(() => document.activeElement?.blur());
}

async function clipRect(page, s) {
	const c = s.clip;
	if (!c) return undefined;
	let x = c.x ?? 0;
	let y = c.y ?? 0;
	if (c.selector) {
		const el = page.locator(c.selector).first();
		await el.evaluate((n) => n.scrollIntoView({ block: 'center' }));
		await page.waitForTimeout(200);
		const box = await el.boundingBox();
		if (!box) throw new Error(`${s.id}: clip.selector ${c.selector} nije vidljiv`);
		const pad = c.pad ?? 0;
		x = Math.max(0, Math.round(box.x - pad + (c.x ?? 0)));
		y = Math.max(0, Math.round(box.y - pad + (c.y ?? 0)));
	}
	return { x, y, width: c.w, height: c.h };
}

export async function capture(list, { origin, out = SCREENS_DIR, log = console.log } = {}) {
	assertDemoUrl(origin);
	const { chromium } = await import('playwright');
	mkdirSync(out, { recursive: true });
	const browser = await chromium.launch();
	let storageState;
	try {
		for (const s of list) {
			const ctx = await browser.newContext({
				viewport: { width: s.viewport.w, height: s.viewport.h },
				deviceScaleFactor: SCALE,
				colorScheme: s.theme,
				reducedMotion: 'reduce',
				locale: 'en-GB',
				timezoneId: 'Europe/Zagreb',
				storageState: s.auth === false ? undefined : storageState,
			});
			await ctx.addInitScript(() => {
				try {
					localStorage.setItem('spaas-lang', 'en');
				} catch {}
			});
			await ctx.route(/^(?!http:\/\/127\.0\.0\.1:18080\/)(?!data:|blob:)/, (r) => r.abort()); // ništa izvan demo klastera
			for (const a of s.actions ?? []) {
				if (a.mock) await ctx.route(origin + a.mock.url, (r) => r.fulfill({ json: a.mock.json }));
			}
			const page = await ctx.newPage();
			const errors = [];
			page.on('pageerror', (e) => errors.push(e.message));
			if (s.auth !== false && !storageState) {
				await page.goto(origin + '/');
				await page.locator('#lu').fill('demo');
				await page.locator('#lp').fill(demoPassword());
				await page.locator('button[type=submit]').click();
				await page.waitForURL((u) => !u.pathname.startsWith('/login'));
				storageState = await ctx.storageState();
			}
			await navigate(page, origin, s.path);
			await page.addStyleTag({ content: STILL_CSS });
			await settle(page);
			for (const a of s.actions ?? []) if (!a.mock) await runAction(page, a);
			await page.addStyleTag({ content: STILL_CSS });
			await settle(page);
			const toasts = await page.locator('.toast').count();
			if (toasts) throw new Error(`${s.id}: na zaslonu je obavijest (.toast)`);
			if (errors.length) throw new Error(`${s.id}: greške na stranici: ${errors.join('; ')}`);
			const file = join(out, `${s.id}.png`);
			await page.screenshot({ path: file, clip: await clipRect(page, s), animations: 'disabled', caret: 'hide' });
			const got = pngSize(readFileSync(file));
			const want = expectedPngSize(s);
			if (got.width !== want.width || got.height !== want.height) {
				throw new Error(`${s.id}: ${got.width}x${got.height}, očekivano ${want.width}x${want.height}`);
			}
			log(`  ${s.id}.png ${got.width}x${got.height}`);
			await ctx.close();
		}
	} finally {
		await browser.close();
	}
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	const args = process.argv.slice(2);
	const list = loadManifest(join(SITE, 'screenshots.yml'));
	const write = () => writeFileSync(join(SITE, 'src/data/screens.ts'), screensModule(list));
	if (args.includes('--data')) {
		write();
	} else {
		const origin = assertDemoUrl(process.env.DEMO_URL ?? DEMO_ORIGIN);
		const ids = args.filter((a) => !a.startsWith('--'));
		const swarm = args.includes('--swarm');
		const chosen = list.filter((s) => (ids.length ? ids.includes(s.id) : swarm ? s.requires === 'swarm' : s.requires !== 'swarm'));
		const unknown = ids.filter((id) => !list.some((s) => s.id === id));
		if (unknown.length) throw new Error(`nepoznati id-evi: ${unknown.join(', ')}`);
		await capture(chosen, { origin });
		write();
	}
}
