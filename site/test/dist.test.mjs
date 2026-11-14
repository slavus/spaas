// Testovi nad izgrađenim dist/ (prvo `npm run build`) i nad lošim primjerima (provjera hvata grešku).
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import {
	checkCssFile,
	checkHomeJsonLd,
	checkLocalUrlsUnderBase,
	checkMeta,
	checkNoExternalResources,
	checkSitemapAndRobots,
	checkThemeFlash,
	jsonLd,
	walk,
} from '../scripts/check-dist.mjs';

const dist = fileURLToPath(new URL('../dist/', import.meta.url));
assert.ok(existsSync(join(dist, 'index.html')), 'nema dist/index.html: prvo pokreni `npm run build`');
const pages = walk(dist).filter((f) => f.endsWith('.html'));
const read = (f) => readFileSync(f, 'utf8');
const home = read(join(dist, 'index.html'));

/** Pokreće provjeru nad svakom stranicom i skuplja greške s imenom datoteke. */
const overPages = (check) => pages.flatMap((f) => check(read(f)).map((e) => `${f.slice(dist.length)}: ${e}`));

const GOOD_HEAD = `<html lang="en"><head><title>T</title>
<meta name="description" content="${'x'.repeat(60)}">
<link rel="canonical" href="https://slavus.github.io/spaas/a/">
<meta property="og:title" content="T"><meta property="og:image" content="https://slavus.github.io/spaas/i.png">
<meta name="twitter:card" content="summary_large_image">`;

describe('dist', () => {
	test('everyPageHasMeta', () => {
		assert.ok(pages.length >= 2);
		assert.deepEqual(overPages(checkMeta), []);
		assert.deepEqual(checkMeta(GOOD_HEAD), []);
		assert.deepEqual(checkMeta(GOOD_HEAD.replace('x'.repeat(60), `a <name>.yml ${'x'.repeat(60)}`)), [], '`>` u atributu');
		const bad = GOOD_HEAD.replace('lang="en"', 'lang="hr"')
			.replace('x'.repeat(60), 'short')
			.replace('https://slavus.github.io/spaas/a/', 'https://example.com/')
			.replace('https://slavus.github.io/spaas/i.png', '/spaas/i.png')
			.replace('summary_large_image', 'summary')
			.replace('<title>T</title>', '');
		assert.equal(checkMeta(bad).length, 6);
	});

	test('homeHasSoftwareApplicationJsonLd', () => {
		assert.deepEqual(checkHomeJsonLd(home), []);
		const ld = (o) => `<script type="application/ld+json">${JSON.stringify(o)}</script>`;
		assert.equal(checkHomeJsonLd('<html></html>').length, 1);
		assert.ok(checkHomeJsonLd(ld({ '@type': 'SoftwareApplication', name: 'spaas' })).length >= 4);
	});

	test('sectionPagesHaveBreadcrumbJsonLd', () => {
		const crumbs = (rel) => {
			const list = jsonLd(read(join(dist, rel))).find((d) => d['@type'] === 'BreadcrumbList');
			return list?.itemListElement.map((i) => [i.position, i.name, i.item]);
		};
		const root = 'https://slavus.github.io/spaas/';
		assert.deepEqual(crumbs('docs/guide/install/index.html'), [
			[1, 'Home', root],
			[2, 'Docs', `${root}docs/`],
			[3, 'Installing spaas', `${root}docs/guide/install/`],
		]);
		assert.deepEqual(crumbs('examples/garage/index.html')?.slice(0, 2), [
			[1, 'Home', root],
			[2, 'Examples', `${root}examples/`],
		]);
		assert.equal(crumbs('reference/app-yml/index.html')?.[1]?.[1], 'Reference');
		assert.deepEqual(crumbs('reference/index.html'), [
			[1, 'Home', root],
			[2, 'Reference', `${root}reference/`],
		]);
		assert.equal(crumbs('index.html'), undefined, 'naslovnica nema breadcrumb');
	});

	test('noExternalResources', () => {
		assert.deepEqual(overPages(checkNoExternalResources), []);
		const css = walk(dist).filter((f) => f.endsWith('.css'));
		assert.ok(css.length > 0);
		assert.deepEqual(css.flatMap((f) => checkCssFile(read(f))), []);
		const bad = `<script src="https://cdn.example.com/x.js"></script>
<link rel="stylesheet" href="https://fonts.googleapis.com/css?family=X">
<link rel="preload" href="//cdn.example.com/f.woff2"><link rel="icon" href="/favicon.ico">
<img src="https://example.com/a.png"><style>@font-face{src:url(https://x.test/f.woff2)}</style>`;
		assert.equal(checkNoExternalResources(bad).length, 6);
		assert.equal(checkCssFile('a{background:url("/img/x.png")} b{background:url(data:image/png;base64,AA)}').length, 1);
		// vanjske poveznice (<a>) su dopuštene
		assert.deepEqual(checkNoExternalResources('<a href="https://github.com/slavus/spaas">GitHub</a>'), []);
	});

	test('allLocalUrlsUnderBase', () => {
		assert.deepEqual(overPages(checkLocalUrlsUnderBase), []);
		const bad = '<a href="/docs/">d</a><img src="/img/a.png" srcset="/spaas/a.png 1x, /b.png 2x"><a href="//x.test/">ok</a>';
		assert.deepEqual(checkLocalUrlsUnderBase(bad), ['href bez base: /docs/', 'src bez base: /img/a.png', 'srcset bez base: /b.png']);
	});

	test('sitemapAndRobots', () => {
		assert.deepEqual(checkSitemapAndRobots(dist), []);
		const urls = [...read(join(dist, 'sitemap-0.xml')).matchAll(/<loc>([^<]*)<\/loc>/g)].map((m) => m[1]);
		assert.ok(urls.includes('https://slavus.github.io/spaas/'));
		assert.ok(!urls.some((u) => u.includes('404')), '404 ne smije biti u sitemapu');
	});

	test('noThemeFlash', () => {
		assert.deepEqual(overPages(checkThemeFlash), []);
		const script = '<script data-theme-init>document.documentElement.dataset.theme="dark"</script>';
		const css = '<link rel="stylesheet" href="/spaas/a.css">';
		assert.deepEqual(checkThemeFlash(`<head>${script}${css}</head>`), []);
		assert.equal(checkThemeFlash(`<head>${css}${script}</head>`).length, 1);
		assert.equal(checkThemeFlash(`<head>${css}</head>`).length, 1);
		const big = `<script data-theme-init>document.documentElement.dataset.theme=1;/*${'x'.repeat(600)}*/</script>`;
		assert.equal(checkThemeFlash(`<head>${big}</head>`).length, 1);
	});
});
