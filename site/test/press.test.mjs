// Task 8: social kartice, press kit, README, tekstovi objava, bez osobnih podataka.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { lintFiles } from '../scripts/copy-lint.mjs';

const repo = fileURLToPath(new URL('../../', import.meta.url));
const at = (p) => join(repo, p);
const site = readFileSync(at('site/src/data/site.ts'), 'utf8');
const constant = (name) => site.match(new RegExp(`export const ${name} =\\s*['"](.*)['"];`))[1];

/** Širina i visina iz PNG IHDR zaglavlja. */
function pngSize(file) {
	const b = readFileSync(file);
	assert.equal(b.toString('ascii', 1, 4), 'PNG', `${file} nije PNG`);
	return { w: b.readUInt32BE(16), h: b.readUInt32BE(20) };
}

test('socialCardsSizes', () => {
	const cards = [
		['site/public/og/default.png', 1200, 630],
		['site/public/og/docs.png', 1200, 630],
		['site/public/og/compare.png', 1200, 630],
		['site/public/og/examples.png', 1200, 630],
		['site/public/og/press.png', 1200, 630],
		['brand/github-social-preview.png', 1280, 640],
	];
	for (const [p, w, h] of cards) {
		assert.ok(existsSync(at(p)), `nema ${p}`);
		assert.deepEqual(pngSize(at(p)), { w, h }, p);
		assert.ok(statSync(at(p)).size < 300 * 1024, `${p} >= 300 KB`);
	}
	assert.ok(existsSync(at('brand/readme-banner.png')), 'nema brand/readme-banner.png');
	assert.ok(statSync(at('brand/readme-banner.png')).size < 300 * 1024);
	assert.equal(constant('DEFAULT_OG_IMAGE'), 'og/default.png');
});

test('pressKitZipContents', () => {
	const zip = at('site/public/press/spaas-press-kit.zip');
	assert.ok(existsSync(zip), 'nema press kita');
	const list = execFileSync('unzip', ['-Z1', zip], { encoding: 'utf8' }).trim().split('\n');
	assert.ok(list.some((f) => /^spaas-press-kit\/logo\/.*\.svg$/.test(f)), 'nema logo SVG');
	assert.ok(list.some((f) => /^spaas-press-kit\/logo\/.*\.png$/.test(f)), 'nema logo PNG');
	assert.ok(list.filter((f) => /^spaas-press-kit\/screenshots\/.*\.png$/.test(f)).length >= 8, '< 8 screenshotova');
	const read = (name) => execFileSync('unzip', ['-p', zip, `spaas-press-kit/${name}`], { encoding: 'utf8' }).trim();
	const short = read('short.txt');
	assert.ok(short.length > 0 && short.length <= 160, `short.txt ima ${short.length} znakova`);
	const long = read('long.txt');
	assert.ok(long.length > 200 && !/\n\s*\n/.test(long), 'long.txt mora biti jedan odlomak');
	assert.ok(statSync(zip).size < 15 * 1024 * 1024, 'press kit prevelik');
});

test('readmeHeader', () => {
	const readme = readFileSync(at('README.md'), 'utf8');
	const head = readme.slice(0, 2500);
	for (const name of ['TAGLINE', 'SUBTITLE']) assert.ok(head.includes(constant(name)), `README bez ${name}`);
	assert.ok(readme.includes(constant('INSTALL_CMD')));
	assert.ok(readme.includes('https://slavus.github.io/spaas/'));
	assert.ok(readme.includes('Apache-2.0'));
	assert.match(head, /<img[^>]+brand\/(logo\/horizontal|readme-banner)/, 'README bez loga');
	assert.match(head, /img\.shields\.io\/github\/v\/release/, 'bez release badgea');
	assert.match(head, /badge\.svg|shields\.io\/github\/actions/, 'bez CI badgea');
	assert.match(readme, /site\/src\/assets\/screens\/[\w-]+\.png/, 'README bez screenshota');
	for (const m of readme.matchAll(/\]\(((?:brand|site|docs)\/[^)#\s]+)/g)) assert.ok(existsSync(at(m[1])), `nema ${m[1]}`);
	for (const m of readme.matchAll(/src="((?:brand|site)\/[^"]+)"/g)) assert.ok(existsSync(at(m[1])), `nema ${m[1]}`);
});

// marketing/ (announcement drafts) is local only and not in git: checked when present
test('postsLinted', (t) => {
	const dir = at('marketing/posts');
	if (!existsSync(dir)) {
		t.skip('marketing/posts is local only');
		return;
	}
	const names = ['show-hn', 'r-selfhosted', 'linkedin', 'product-hunt'];
	for (const n of names) {
		const text = readFileSync(join(dir, `${n}.md`), 'utf8');
		assert.match(text, /^## Title/m, `${n}: bez naslova`);
		assert.match(text, /^## Body/m, `${n}: bez tijela`);
		assert.match(text, /^## Community rules/m, `${n}: bez napomene o pravilima`);
	}
	const files = readdirSync(dir).map((f) => join(dir, f));
	assert.deepEqual(lintFiles(files, repo), []);
});

test('pressPage', () => {
	// Nad izgrađenim dist/ (prvo `npm run build`).
	const html = readFileSync(at('site/dist/press/index.html'), 'utf8');
	assert.match(html, /href="\/spaas\/press\/spaas-press-kit\.zip"/, 'nema poveznice na ZIP');
	assert.ok(existsSync(at('site/dist/press/spaas-press-kit.zip')));
	assert.match(html, /@slavus/);
	assert.match(html, /Apache-2\.0/);
	assert.match(html, /og\/press\.png/);
	assert.match(readFileSync(at('site/dist/compare/index.html'), 'utf8'), /og\/compare\.png/);
	assert.match(readFileSync(at('site/dist/index.html'), 'utf8'), /href="\/spaas\/press\/"/, 'podnožje bez press kita');
	const footer = readFileSync(at('site/src/components/Footer.astro'), 'utf8');
	assert.match(footer, /withBase\('press\/'\)/, 'podnožje bez poveznice na press kit');
});

test('noPersonalData', () => {
	const files = [
		'README.md',
		'site/src/pages/press.astro',
		...(existsSync(at('marketing/posts')) ? readdirSync(at('marketing/posts')).map((f) => `marketing/posts/${f}`) : []),
	];
	const kit = at('site/public/press/spaas-press-kit.zip');
	const texts = files.map((f) => [f, readFileSync(at(f), 'utf8')]);
	for (const n of ['short.txt', 'long.txt', 'facts.txt'])
		texts.push([n, execFileSync('unzip', ['-p', kit, `spaas-press-kit/${n}`], { encoding: 'utf8' })]);
	for (const [f, t] of texts) {
		assert.doesNotMatch(t, /hrvoje|slavi[cč]ek/i, `${f}: osobno ime`);
		assert.doesNotMatch(t, /[\w.+-]+@[\w-]+\.[\w.]+/, `${f}: e-mail`);
	}
});

test('faviconHasOutline', () => {
	for (const p of ['brand/favicon/favicon.svg', 'site/public/favicon.svg'])
		assert.match(readFileSync(at(p), 'utf8'), /stroke="#2c3b4c"/, `${p}: bez --scr2 obruba`);
});

test('themeProviderFollowsOsInAuto', () => {
	const src = readFileSync(at('site/src/components/ThemeProvider.astro'), 'utf8');
	assert.match(src, /matchMedia\('\(prefers-color-scheme: light\)'\)[\s\S]*addEventListener\('change'/);
});

test('licenseSpellingUs', () => {
	const files = ['site/src/data/press.ts', 'site/src/data/site.ts', 'site/src/pages/press.astro', 'README.md', 'brand/README.md'];
	const posts = join(repo, 'marketing/posts');
	if (existsSync(posts)) for (const f of readdirSync(posts)) files.push(`marketing/posts/${f}`);
	for (const f of files) {
		if (!existsSync(at(f)) || statSync(at(f)).isDirectory()) continue;
		assert.doesNotMatch(readFileSync(at(f), 'utf8'), /\blicence\b/i, f);
	}
});
