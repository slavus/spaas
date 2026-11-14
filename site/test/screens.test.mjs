// Screenshotovi i video iz demo klastera (Task 4b, Review Focus 4): svaka slika na koju sadržaj upućuje postoji u
// manifestu i na disku, s točnim dimenzijama; alt je opis; skripta snima samo demo klaster; video je malen.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';
import { loadManifest, assertDemoUrl, pngSize, expectedPngSize, screensModule, SCREENS_DIR } from '../scripts/screenshots.mjs';

const site = join(dirname(fileURLToPath(import.meta.url)), '..');
const repo = join(site, '..');
const manifest = loadManifest(join(site, 'screenshots.yml'));
const byId = new Map(manifest.map((s) => [s.id, s]));

const REQUIRED = ['topology', 'services', 'service-detail', 'deploy-diff', 'routes', 'backups', 'restore', 'upgrades',
	'users-rights', 'metrics-node', 'metrics-service', 'logs-live', 'alerts', 'cluster-settings', 'network-swarm',
	'node-chassis', 'node-wizard', 'node-profiles', 'new-service', 'adopt-server', 'command-palette', 'setup-wizard', 'self-upgrade', 'login'];

function walk(dir, ok) {
	if (!existsSync(dir)) return [];
	return readdirSync(dir, { withFileTypes: true }).flatMap((e) => {
		const p = join(dir, e.name);
		if (e.isDirectory()) return e.name === 'node_modules' ? [] : walk(p, ok);
		return ok(p) ? [p] : [];
	});
}

test('manifestHasRequiredScreens', () => {
	for (const id of REQUIRED) {
		assert.equal(byId.get(id)?.theme, 'light', `${id}: nema svijetle varijante`);
	}
	// GUI nema tamni način: tamne varijante bi bile kopije svijetlih
	assert.deepEqual(manifest.filter((s) => s.theme !== 'light').map((s) => s.id), []);
});

test('everyReferencedScreenExists', () => {
	const files = [
		...walk(join(site, 'src'), (p) => /\.(md|mdx|astro)$/.test(p) && !p.includes('/content/docs/docs/guide/')),
		...walk(join(repo, 'docs/guide'), (p) => p.endsWith('.md')),
	];
	const refs = [];
	for (const f of files) {
		const text = readFileSync(f, 'utf8');
		for (const m of text.matchAll(/\]\(screen:([\w-]+)\)/g)) refs.push([f, m[1]]);
		for (const m of text.matchAll(/<Screen\s[^>]*\bid=["']([\w-]+)["']/g)) refs.push([f, m[1]]);
	}
	for (const [f, id] of refs) {
		assert.ok(byId.has(id), `${f}: screen:${id} nije u site/screenshots.yml`);
		assert.ok(existsSync(join(SCREENS_DIR, `${id}.png`)), `${f}: nema ${id}.png`);
	}
	for (const s of manifest) assert.ok(existsSync(join(SCREENS_DIR, `${s.id}.png`)), `nema slike ${s.id}.png`);
});

test('dimensionsMatchManifest', () => {
	for (const s of manifest) {
		const file = join(SCREENS_DIR, `${s.id}.png`);
		assert.deepEqual(pngSize(readFileSync(file)), expectedPngSize(s), `${s.id}.png`);
	}
	const generated = readFileSync(join(site, 'src/data/screens.ts'), 'utf8');
	assert.equal(generated, screensModule(manifest), 'src/data/screens.ts nije generiran iz manifesta (npm run screens:data)');
});

test('altNotEmptyAndNotFilename', () => {
	for (const s of manifest) {
		const alt = s.alt.trim();
		assert.ok(alt.length >= 25, `${s.id}: alt prekratak`);
		assert.doesNotMatch(alt, /\.(png|webp|avif|jpe?g)\b|^[\w-]+$|screenshot/i, `${s.id}: alt nije opis`);
		assert.notEqual(alt.toLowerCase(), s.id.replace(/-/g, ' '), `${s.id}: alt je samo id`);
	}
});

test('noRealData', () => {
	assert.doesNotThrow(() => assertDemoUrl('http://127.0.0.1:18080'));
	for (const bad of ['http://localhost:8080', 'http://127.0.0.1:8080', 'https://spaas.example.com', 'http://10.0.0.5:18080']) {
		assert.throws(() => assertDemoUrl(bad), /demo/, bad);
	}
	for (const s of manifest) {
		assert.match(s.path, /^\/(?!\/)/, `${s.id}: put mora biti relativan na DEMO_URL`);
		assert.doesNotMatch(JSON.stringify(s), /:\/\//, `${s.id}: manifest ne smije imati apsolutne URL-ove`);
	}
	const rejected = (() => {
		try {
			loadManifest(null, [{ id: 'x', path: 'http://evil/', viewport: { w: 800, h: 600 }, theme: 'light', alt: 'x'.repeat(30) }]);
			return false;
		} catch {
			return true;
		}
	})();
	assert.ok(rejected, 'loadManifest prihvaća apsolutni URL');
});

function probe(file) {
	return JSON.parse(execFileSync('ffprobe', ['-v', 'error', '-show_streams', '-show_format', '-of', 'json', file], { encoding: 'utf8' }));
}

test('videoUnder1MB', () => {
	const webm = join(site, 'public/media/deploy.webm');
	assert.ok(existsSync(webm), 'nema public/media/deploy.webm');
	assert.ok(statSync(webm).size < 1024 * 1024, `deploy.webm ${statSync(webm).size} B >= 1 MB`);
	const info = probe(webm);
	assert.ok(Number(info.format.duration) <= 20, `deploy.webm traje ${info.format.duration} s`);
	assert.ok(!info.streams.some((x) => x.codec_type === 'audio'), 'deploy.webm ima zvuk');
	// MP4 (H.264) za preglednike bez WebM-a (Safari < 17)
	const mp4 = join(site, 'public/media/deploy.mp4');
	assert.ok(existsSync(mp4), 'nema public/media/deploy.mp4');
	assert.ok(statSync(mp4).size < 1024 * 1024, `deploy.mp4 ${statSync(mp4).size} B >= 1 MB`);
	const mp4Info = probe(mp4);
	assert.deepEqual(mp4Info.streams.map((x) => x.codec_type), ['video'], 'deploy.mp4 smije imati samo video');
	assert.equal(mp4Info.streams[0].codec_name, 'h264');
	assert.ok(Number(mp4Info.format.duration) <= 20, `deploy.mp4 traje ${mp4Info.format.duration} s`);
	const gif = join(site, 'public/media/deploy.gif');
	assert.ok(existsSync(gif), 'nema public/media/deploy.gif (README)');
	assert.ok(statSync(gif).size < 3 * 1024 * 1024, `deploy.gif ${statSync(gif).size} B >= 3 MB`);
});

test('syncGuideResolvesScreenIds', async () => {
	const { syncGuide } = await import('../scripts/sync-guide.mjs');
	const { screenPaths } = await import('../scripts/screenshots.mjs');
	const { mkdtempSync, writeFileSync, mkdirSync, rmSync } = await import('node:fs');
	const { tmpdir } = await import('node:os');
	const dir = mkdtempSync(join(tmpdir(), 'screens-'));
	try {
		mkdirSync(join(dir, 'in'));
		writeFileSync(join(dir, 'in/x.md'), '# X\n\nIntro text for the page.\n\n![The topology](screen:topology)\n');
		await syncGuide({ from: join(dir, 'in'), to: join(dir, 'out'), base: '/spaas/', screens: screenPaths(manifest) });
		const out = readFileSync(join(dir, 'out/x.md'), 'utf8');
		const m = out.match(/!\[The topology\]\(([^)]+)\)/);
		assert.ok(m, out);
		assert.ok(existsSync(join(dir, 'out', m[1])) || m[1].endsWith('assets/screens/topology.png'), m[1]);
	} finally {
		rmSync(dir, { recursive: true, force: true });
	}
});
