// Provjere izgrađenog dist/ (zadnji korak `npm run build`; testovi u test/dist.test.mjs koriste iste funkcije).
// HTML je naš vlastiti izlaz Astra, pa je jednostavan parser oznaka dovoljan.
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

export const SITE_ROOT = 'https://slavus.github.io/spaas/';
export const BASE = '/spaas/';
export const THEME_SCRIPT_MAX_BYTES = 600;

/** Sve datoteke ispod `dir` (rekurzivno). */
export function walk(dir) {
	return readdirSync(dir).flatMap((name) => {
		const p = join(dir, name);
		return statSync(p).isDirectory() ? walk(p) : [p];
	});
}

/** Oznake `<tag ...>` s atributima (bez sadržaja). */
export function tags(html, name) {
	// Atributi u navodnicima smiju sadržavati `>` (Astro ga ne escapea, npr. `profiles/<name>.yml` u opisu).
	const re = new RegExp(`<${name}\\b((?:[^>"']|"[^"]*"|'[^']*')*)>`, 'gi');
	return [...html.matchAll(re)].map((m) => ({ index: m.index, attrs: parseAttrs(m[1]) }));
}

export function parseAttrs(src) {
	const attrs = {};
	for (const m of src.matchAll(/([\w:-]+)(?:\s*=\s*("([^"]*)"|'([^']*)'|([^\s"'>]+)))?/g)) {
		attrs[m[1].toLowerCase()] = m[3] ?? m[4] ?? m[5] ?? '';
	}
	return attrs;
}

const decode = (s) =>
	s.replace(/&#39;/g, "'").replace(/&quot;/g, '"').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&amp;/g, '&');

const metaContent = (html, key, value) =>
	tags(html, 'meta').find((t) => t.attrs[key] === value)?.attrs.content;

/** everyPageHasMeta */
export function checkMeta(html) {
	const errors = [];
	const title = html.match(/<title>([^<]*)<\/title>/)?.[1];
	if (!title?.trim()) errors.push('nema <title>');
	const desc = metaContent(html, 'name', 'description');
	if (desc === undefined) errors.push('nema meta description');
	else if (decode(desc).length < 50 || decode(desc).length > 160)
		errors.push(`meta description ima ${decode(desc).length} znakova (treba 50–160)`);
	const canonical = tags(html, 'link').find((t) => t.attrs.rel === 'canonical')?.attrs.href;
	if (!canonical?.startsWith(SITE_ROOT)) errors.push(`canonical ne počinje s ${SITE_ROOT}: ${canonical}`);
	if (!metaContent(html, 'property', 'og:title')) errors.push('nema og:title');
	const image = metaContent(html, 'property', 'og:image');
	if (!image?.startsWith(SITE_ROOT)) errors.push(`og:image nije apsolutni URL pod base: ${image}`);
	if (metaContent(html, 'name', 'twitter:card') !== 'summary_large_image') errors.push('twitter:card nije summary_large_image');
	if (!/<html\b[^>]*\blang="en"/.test(html)) errors.push('html nema lang="en"');
	return errors;
}

/** JSON-LD blokovi stranice. */
export function jsonLd(html) {
	return [...html.matchAll(/<script\b[^>]*type="application\/ld\+json"[^>]*>([\s\S]*?)<\/script>/g)].map((m) =>
		JSON.parse(m[1]),
	);
}

/** homeHasSoftwareApplicationJsonLd */
export function checkHomeJsonLd(html) {
	const app = jsonLd(html).find((d) => d['@type'] === 'SoftwareApplication');
	if (!app) return ['naslovnica nema SoftwareApplication JSON-LD'];
	const errors = [];
	const expect = {
		name: 'spaas',
		license: 'https://www.apache.org/licenses/LICENSE-2.0',
		operatingSystem: 'Linux',
		applicationCategory: 'DeveloperApplication',
	};
	for (const [k, v] of Object.entries(expect)) if (app[k] !== v) errors.push(`${k} je ${app[k]}, treba ${v}`);
	if (app.author?.url !== 'https://github.com/slavus') errors.push(`author.url je ${app.author?.url}`);
	return errors;
}

const isExternal = (url) => /^(https?:)?\/\//i.test(url);
const isLocalAbsolute = (url) => url.startsWith('/') && !url.startsWith('//');
const srcsetUrls = (v) => v.split(',').map((s) => s.trim().split(/\s+/)[0]).filter(Boolean);

/** CSS url(...) vrijednosti, bez data: URI-ja. */
export function cssUrls(css) {
	return [...css.matchAll(/url\(\s*(['"]?)([^'")]+)\1\s*\)/g)].map((m) => m[2]).filter((u) => !u.startsWith('data:'));
}

/** noExternalResources: resursi koje preglednik sam učitava moraju biti pod /spaas/. */
export function checkNoExternalResources(html) {
	const errors = [];
	const bad = (what, url) => {
		if (isExternal(url) || (isLocalAbsolute(url) && !url.startsWith(BASE)))
			errors.push(`${what} izvan ${BASE}: ${url}`);
	};
	for (const { attrs } of tags(html, 'script')) if (attrs.src) bad('script', attrs.src);
	for (const { attrs } of tags(html, 'link')) {
		const rel = (attrs.rel ?? '').toLowerCase().split(/\s+/);
		if (rel.some((r) => ['stylesheet', 'preload', 'modulepreload', 'icon', 'apple-touch-icon', 'manifest'].includes(r)))
			bad(`link[rel=${attrs.rel}]`, attrs.href ?? '');
	}
	for (const name of ['img', 'source', 'video', 'audio', 'iframe']) {
		for (const { attrs } of tags(html, name)) {
			if (attrs.src) bad(name, attrs.src);
			if (attrs.srcset) srcsetUrls(attrs.srcset).forEach((u) => bad(`${name} srcset`, u));
		}
	}
	for (const m of html.matchAll(/<style\b[^>]*>([\s\S]*?)<\/style>|\sstyle="([^"]*)"/g))
		cssUrls(decode(m[1] ?? m[2])).forEach((u) => bad('css url()', u));
	return errors;
}

/** Za CSS datoteke iz dist/. */
export function checkCssFile(css) {
	return cssUrls(css)
		.filter((u) => isExternal(u) || (isLocalAbsolute(u) && !u.startsWith(BASE)))
		.map((u) => `css url() izvan ${BASE}: ${u}`);
}

/** allLocalUrlsUnderBase: svaki href/src/srcset/poster koji počinje s / počinje s /spaas/. */
export function checkLocalUrlsUnderBase(html) {
	const errors = [];
	for (const m of html.matchAll(/\s(href|src|srcset|poster|action|data-src)="([^"]*)"/g)) {
		const urls = m[1] === 'srcset' ? srcsetUrls(m[2]) : [m[2]];
		for (const u of urls) if (isLocalAbsolute(u) && !u.startsWith(BASE)) errors.push(`${m[1]} bez base: ${u}`);
	}
	return errors;
}

/** sitemapAndRobots */
export function checkSitemapAndRobots(dist) {
	const errors = [];
	const index = join(dist, 'sitemap-index.xml');
	if (!existsSync(index)) return ['nema sitemap-index.xml'];
	const locs = (xml) => [...xml.matchAll(/<loc>([^<]*)<\/loc>/g)].map((m) => m[1]);
	const sitemaps = locs(readFileSync(index, 'utf8'));
	if (!sitemaps.length) errors.push('sitemap-index.xml je prazan');
	for (const url of sitemaps) {
		if (!url.startsWith(SITE_ROOT)) errors.push(`sitemap izvan base: ${url}`);
		const file = join(dist, url.slice(SITE_ROOT.length));
		if (!existsSync(file)) {
			errors.push(`nema ${url}`);
			continue;
		}
		for (const page of locs(readFileSync(file, 'utf8')))
			if (!page.startsWith(SITE_ROOT)) errors.push(`URL u sitemapu izvan base: ${page}`);
	}
	const robots = existsSync(join(dist, 'robots.txt')) ? readFileSync(join(dist, 'robots.txt'), 'utf8') : '';
	if (!robots.includes(`Sitemap: ${SITE_ROOT}sitemap-index.xml`)) errors.push('robots.txt ne upućuje na sitemap-index.xml');
	return errors;
}

/** noThemeFlash: inline skripta teme u <head>, prije prvog stylesheeta, kraća od 600 B. */
export function checkThemeFlash(html) {
	const head = html.slice(0, html.indexOf('</head>'));
	const m = head.match(/<script\b[^>]*data-theme-init[^>]*>([\s\S]*?)<\/script>/);
	if (!m) return ['nema inline skripte teme (script[data-theme-init]) u <head>'];
	const errors = [];
	const size = Buffer.byteLength(m[1]);
	if (size >= THEME_SCRIPT_MAX_BYTES) errors.push(`skripta teme ima ${size} B (< ${THEME_SCRIPT_MAX_BYTES})`);
	if (!m[1].includes('dataset.theme')) errors.push('skripta teme ne postavlja data-theme');
	const firstCss = tags(head, 'link').find(
		(t) => t.attrs.rel === 'stylesheet' && (t.attrs.media ?? 'all') !== 'print',
	);
	if (firstCss && firstCss.index < m.index) errors.push('stylesheet se učitava prije skripte teme');
	return errors;
}

/**
 * Stranice iz glavne navigacije koje nastaju u kasnijim zadacima (6b: examples, reference; 7: compare).
 * Svaki zadatak briše svoju stavku kad stranica postoji.
 */
export const PENDING_PAGES = ['/spaas/examples/', '/spaas/reference/', '/spaas/compare/'];

/** internalLinksResolve: svaki `href` pod /spaas/ ili `#sidro` vodi na postojeću datoteku/stranicu i sidro. */
export function checkInternalLinks(dist) {
	const errors = [];
	const idCache = new Map();
	const ids = (file) => {
		if (!idCache.has(file))
			idCache.set(file, new Set([...readFileSync(file, 'utf8').matchAll(/\sid="([^"]+)"/g)].map((m) => decode(m[1]))));
		return idCache.get(file);
	};
	for (const file of walk(dist).filter((f) => f.endsWith('.html'))) {
		const rel = relative(dist, file);
		for (const m of readFileSync(file, 'utf8').matchAll(/<a\b[^>]*\shref="([^"]*)"/g)) {
			const href = decode(m[1]);
			if (href === '#') continue;
			const [path, hash] = href.split('#');
			let target = file;
			if (path) {
				if (!path.startsWith(BASE) || PENDING_PAGES.includes(path)) continue;
				const local = join(dist, decodeURIComponent(path.slice(BASE.length)));
				target = path.endsWith('/') ? join(local, 'index.html') : local;
				if (!existsSync(target)) {
					errors.push(`${rel}: nema stranice ${path}`);
					continue;
				}
			}
			if (hash && target.endsWith('.html') && !ids(target).has(decodeURIComponent(hash)))
				errors.push(`${rel}: nema sidra ${href}`);
		}
	}
	return errors;
}

/** Sve provjere nad dist/; vraća popis grešaka s putanjom. */
export function checkDist(dist) {
	const errors = [];
	const files = walk(dist);
	const add = (file, list) => list.forEach((e) => errors.push(`${relative(dist, file)}: ${e}`));
	const pages = files.filter((f) => f.endsWith('.html'));
	if (!pages.length) errors.push('dist nema HTML stranica');
	for (const file of pages) {
		const html = readFileSync(file, 'utf8');
		add(file, checkMeta(html));
		add(file, checkNoExternalResources(html));
		add(file, checkLocalUrlsUnderBase(html));
		add(file, checkThemeFlash(html));
	}
	const home = join(dist, 'index.html');
	if (existsSync(home)) add(home, checkHomeJsonLd(readFileSync(home, 'utf8')));
	else errors.push('nema index.html');
	for (const file of files.filter((f) => f.endsWith('.css')))
		add(file, checkCssFile(readFileSync(file, 'utf8')));
	errors.push(...checkSitemapAndRobots(dist));
	errors.push(...checkInternalLinks(dist));
	const manifest = join(dist, 'site.webmanifest');
	if (existsSync(manifest)) {
		const m = JSON.parse(readFileSync(manifest, 'utf8'));
		for (const u of [m.start_url, m.scope, ...(m.icons ?? []).map((i) => i.src)])
			if (!u?.startsWith(BASE)) errors.push(`site.webmanifest: URL bez base: ${u}`);
	} else errors.push('nema site.webmanifest');
	return errors;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
	const dist = fileURLToPath(new URL('../dist/', import.meta.url));
	const errors = checkDist(dist);
	if (errors.length) {
		console.error(`check-dist: ${errors.length} grešaka\n${errors.map((e) => `  ${e}`).join('\n')}`);
		process.exit(1);
	}
	console.log('check-dist: OK');
}
