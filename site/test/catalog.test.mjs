// Stranica kataloga (plan 11, Task 7) nad izgrađenim dist/catalog/index.html (prvo `npm run build`):
// svaki unos iz catalog/index.yml ima karticu s imenom, opisom, licencom, izvorom, min RAM-om i statusom.
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { loadCatalog } from '../src/data/catalog.mjs';
import { lintText } from '../scripts/copy-lint.mjs';

const distPage = fileURLToPath(new URL('../dist/catalog/index.html', import.meta.url));
const distHome = fileURLToPath(new URL('../dist/index.html', import.meta.url));
const guide = readFileSync(new URL('../../docs/guide/templates.md', import.meta.url), 'utf8');
const readme = readFileSync(new URL('../../README.md', import.meta.url), 'utf8');
const catalog = loadCatalog();

const text = (s) =>
	s
		.replace(/<[^>]+>/g, ' ')
		.replace(/&#39;|&#x27;|&apos;/g, "'")
		.replace(/&quot;/g, '"')
		.replace(/&amp;/g, '&')
		.replace(/&lt;/g, '<')
		.replace(/&gt;/g, '>')
		.replace(/\s+/g, ' ')
		.trim();

/** HTML kartice predloška (`<article id="t-<id>">…</article>`). */
function card(html, id) {
	const m = html.match(new RegExp(`<article[^>]*\\sid="t-${id}"[^>]*>([\\s\\S]*?)</article>`));
	assert.ok(m, `nema kartice t-${id}`);
	return m[1];
}

const page = () => {
	assert.ok(existsSync(distPage), 'nema dist/catalog/index.html: prvo pokreni `npm run build`');
	return readFileSync(distPage, 'utf8');
};

test('catalogPageListsEveryEntry', () => {
	const html = page();
	assert.ok(catalog.length >= 20, `samo ${catalog.length} unosa`);
	assert.equal((html.match(/<article\b/g) ?? []).length, catalog.length, 'broj kartica != broj unosa');
	for (const t of catalog) {
		const c = text(card(html, t.id));
		assert.ok(c.includes(t.name), `${t.id}: nema imena ${t.name}`);
		assert.ok(c.includes(t.description), `${t.id}: nema opisa`);
		assert.ok(c.includes(t.summary), `${t.id}: nema sažetka notes`);
		assert.match(card(html, t.id), new RegExp(`href="${t.source}"`), `${t.id}: nema poveznice na izvor`);
		assert.ok(guide.includes(`\`${t.id}\``), `docs/guide/templates.md ne navodi ${t.id}`);
	}
	assert.ok(!catalog.some((t) => t.id === 'metabase'), 'metabase je izbačen (open-core)');
	// glavna navigacija i README vode na stranicu
	assert.match(readFileSync(distHome, 'utf8'), /<nav class="site-nav[^"]*" aria-label="Main">(?:(?!<\/nav>)[\s\S])*href="\/spaas\/catalog\/"/);
	assert.match(readme, /## Template catalogue[\s\S]*slavus\.github\.io\/spaas\/catalog\//);
});

test('statusAndLicenseShown', () => {
	const html = page();
	for (const t of catalog) {
		const c = text(card(html, t.id));
		assert.ok(c.includes(t.license), `${t.id}: nema licence ${t.license}`);
		assert.ok(new RegExp(`\\b${t.status}\\b`, 'i').test(c), `${t.id}: nema statusa ${t.status}`);
		assert.ok(c.includes(`${t.minMemoryMb} MB`), `${t.id}: nema min RAM ${t.minMemoryMb} MB`);
		assert.ok(c.includes(t.version), `${t.id}: nema verzije ${t.version}`);
	}
	const drafts = catalog.filter((t) => t.status === 'draft').length;
	assert.ok(text(html).includes(`${catalog.length - drafts} stable`), 'nema broja stabilnih');
});

test('catalogCopyLint', () => {
	const problems = catalog.flatMap((t) => lintText([t.name, t.description, t.summary].join('\n\n')));
	assert.deepEqual(problems, []);
	for (const t of catalog.filter((x) => x.summary)) {
		assert.ok(t.summary.length <= 300, `${t.id}: sažetak notes ima ${t.summary.length} znakova`);
		assert.match(t.summary, /[.!?)]$/, `${t.id}: sažetak nije cijela rečenica`);
	}
});
