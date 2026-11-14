// Task 3: upute iz docs/guide. Testovi pretvorbe rade nad privremenim direktorijem; testovi sidara i
// poveznica rade nad izgrađenim dist/ (prvo `npm run build`).
import assert from 'node:assert/strict';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { describe, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkInternalLinks, walk } from '../scripts/check-dist.mjs';
import { codeGuideRefs, slugify, syncGuide } from '../scripts/sync-guide.mjs';

const BASE = '/spaas/';
const REPO = fileURLToPath(new URL('../../', import.meta.url));
const dist = fileURLToPath(new URL('../dist/', import.meta.url));

/** Privremeni docs/guide s danim datotekama; vraća { from, to }. */
function fixture(files) {
	const root = mkdtempSync(join(tmpdir(), 'sync-guide-'));
	const from = join(root, 'docs/guide');
	mkdirSync(from, { recursive: true });
	for (const [name, text] of Object.entries(files)) writeFileSync(join(from, name), text);
	return { from, to: join(root, 'out') };
}

const frontmatter = (text) => text.match(/^---\n([\s\S]*?)\n---\n/)?.[1] ?? '';

describe('syncGuide', () => {
	test('titleFromFirstHeading', async () => {
		const long = 'word '.repeat(60).trim();
		const { from, to } = fixture({
			'install.md': '# Installing spaas\n\nspaas runs on the **edge node**: the `server` that [receives](network.md) traffic.\n\n## Next\n\ntext\n',
			'long.md': `# Long\n\n${long}\n`,
		});
		const { pages, anchors } = await syncGuide({ from, to, base: BASE });
		assert.deepEqual(pages.sort(), ['install', 'long']);
		const out = readFileSync(join(to, 'install.md'), 'utf8');
		const fm = frontmatter(out);
		assert.match(fm, /^title: "Installing spaas"$/m);
		assert.match(fm, /^description: "spaas runs on the edge node: the server that receives traffic."$/m);
		assert.doesNotMatch(out.slice(out.indexOf('\n---\n') + 5), /^# /m, 'prvi naslov ostaje u tijelu');
		const desc = JSON.parse(frontmatter(readFileSync(join(to, 'long.md'), 'utf8')).match(/^description: (.*)$/m)[1]);
		assert.ok(desc.length <= 160, `description ima ${desc.length} znakova`);
		assert.deepEqual(anchors.get('install'), ['next']);
	});

	test('rewritesRelativeLinks', async () => {
		const { from, to } = fixture({
			'a.md': [
				'# A',
				'',
				'See [install](install.md#existing-server), [net](network.md), [here](#local) and',
				'[deploy](../../deploy/README.md), [web](https://example.com/x.md).',
				'',
				'```sh',
				'echo [x](install.md)',
				'```',
				'',
			].join('\n'),
		});
		await syncGuide({ from, to, base: BASE });
		const out = readFileSync(join(to, 'a.md'), 'utf8');
		assert.match(out, /\[install\]\(\/spaas\/docs\/guide\/install\/#existing-server\)/);
		assert.match(out, /\[net\]\(\/spaas\/docs\/guide\/network\/\)/);
		assert.match(out, /\[here\]\(#local\)/);
		assert.match(out, /\[deploy\]\(https:\/\/github\.com\/slavus\/spaas\/blob\/main\/deploy\/README\.md\)/);
		assert.match(out, /\[web\]\(https:\/\/example\.com\/x\.md\)/);
		assert.match(out, /echo \[x\]\(install\.md\)/, 'kod u ograđenom bloku se ne mijenja');
	});

	test('rewritesImages', async () => {
		const { from, to } = fixture({ 'a.md': '# A\n\n![Topology](screen:topology)\n' });
		await syncGuide({
			from,
			to,
			base: BASE,
			screens: { topology: { path: join(to, '../assets/screens/topology.png') } },
		});
		assert.match(readFileSync(join(to, 'a.md'), 'utf8'), /!\[Topology\]\(\.\.\/assets\/screens\/topology\.png\)/);

		const missing = fixture({ 'a.md': '# A\n\n![x](screen:nope)\n' });
		await assert.rejects(syncGuide({ ...missing, base: BASE }), /a\.md: screen:nope.*manifest/);
		const relative = fixture({ 'a.md': '# A\n\n![x](img/foo.png)\n' });
		await assert.rejects(syncGuide({ ...relative, base: BASE }), /a\.md: img\/foo\.png.*screen:<id>/);
	});

	test('slugifyMatchesStarlight', () => {
		assert.equal(slugify('Services with `docker compose`'), 'services-with-docker-compose');
		assert.equal(slugify('`cluster.yml`'), 'clusteryml');
		assert.equal(slugify('REPO_FORMAT_NEWER: read-only controller'), 'repo_format_newer-read-only-controller');
	});
});

describe('dist guide', () => {
	assert.ok(existsSync(join(dist, 'index.html')), 'nema dist/index.html: prvo pokreni `npm run build`');
	const page = (name) => join(dist, 'docs/guide', name, 'index.html');
	const ids = (file) => new Set([...readFileSync(file, 'utf8').matchAll(/\sid="([^"]+)"/g)].map((m) => m[1]));

	test('everyGuidePageBuilt', () => {
		const names = walk(join(REPO, 'docs/guide')).filter((f) => f.endsWith('.md'));
		assert.ok(names.length >= 10);
		for (const f of names) {
			const name = f.split('/').pop().replace(/\.md$/, '');
			assert.ok(existsSync(page(name)), `nema stranice /spaas/docs/guide/${name}/`);
		}
		assert.ok(existsSync(join(dist, 'docs/index.html')), 'nema /spaas/docs/');
	});

	test('anchorsFromCodeExist', () => {
		const refs = codeGuideRefs(REPO);
		assert.ok(refs.some((r) => r.anchor === 'existing-server'), 'install.sh upućuje na install.md#existing-server');
		assert.ok(refs.some((r) => r.page === 'translations'), 'GUI upućuje na translations.md');
		const errors = [];
		for (const r of refs) {
			if (!existsSync(page(r.page))) errors.push(`${r.file}: nema stranice ${r.page}`);
			else if (r.anchor && !ids(page(r.page)).has(r.anchor)) errors.push(`${r.file}: nema sidra ${r.page}#${r.anchor}`);
		}
		assert.deepEqual(errors, []);
	});

	test('internalLinksResolve', () => {
		assert.deepEqual(checkInternalLinks(dist), []);
		const bad = mkdtempSync(join(tmpdir(), 'links-'));
		mkdirSync(join(bad, 'a'));
		writeFileSync(join(bad, 'a/index.html'), '<h2 id="x">X</h2><a href="/spaas/a/#x">ok</a><a href="/spaas/a/#y">bad anchor</a><a href="/spaas/b/">bad page</a><a href="#x">ok</a><a href="#z">bad local</a>');
		assert.deepEqual(checkInternalLinks(bad).sort(), [
			'a/index.html: nema sidra /spaas/a/#y',
			'a/index.html: nema sidra #z',
			'a/index.html: nema stranice /spaas/b/',
		].sort());
	});
});
