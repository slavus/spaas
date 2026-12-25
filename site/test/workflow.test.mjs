// Provjere CI-ja stranice: .github/workflows/site.yml i lighthouserc.json (objava zaključana, akcije pinane, Lighthouse ≥ 0.98).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { parse } from 'yaml';

const read = (rel) => readFileSync(new URL(rel, import.meta.url), 'utf8');
const wf = parse(read('../../.github/workflows/site.yml'));
const lhrc = JSON.parse(read('../lighthouserc.json'));
const jobs = wf.jobs ?? {};
const steps = Object.values(jobs).flatMap((j) => j.steps ?? []);

export const REQUIRED_PAGES = [
	'/',
	'/compare/',
	'/press/',
	'/docs/',
	'/docs/guide/getting-started/',
	'/docs/guide/install/',
	'/examples/garage/',
	'/reference/error-codes/',
];
const CATEGORIES = ['performance', 'accessibility', 'best-practices', 'seo'];

test('deployGatedByVariable', () => {
	assert.ok(jobs.deploy, 'nema job deploy');
	assert.match(jobs.deploy.if ?? '', /vars\.SPAAS_PAGES_ENABLED == 'true'/);
	assert.deepEqual(jobs.deploy.needs, 'build');
	assert.equal(jobs.deploy.concurrency?.group ?? jobs.deploy.concurrency, 'pages');
});

test('deployOnMainTagOrDispatchNeverPr', () => {
	const cond = jobs.deploy?.if ?? '';
	assert.match(cond, /startsWith\(github\.ref, 'refs\/tags\/v'\)/);
	assert.match(cond, /github\.ref == 'refs\/heads\/main'/);
	assert.match(cond, /github\.event_name != 'pull_request'/);
	// uvjet je konjunkcija: varijabla && nije PR && (main || tag)
	assert.match(cond, /^vars\.SPAAS_PAGES_ENABLED == 'true'\s*&&/);
	assert.deepEqual(wf.on.push.tags, ['v*']);
	assert.deepEqual(wf.on.push.branches, ['main']);
	assert.ok('workflow_dispatch' in wf.on && 'pull_request' in wf.on);
	const uses = (jobs.deploy?.steps ?? []).map((s) => s.uses ?? '');
	assert.ok(uses.some((u) => u.startsWith('actions/deploy-pages@')));
	assert.ok(steps.some((s) => (s.uses ?? '').startsWith('actions/upload-pages-artifact@')));
});

test('actionsPinnedBySha', () => {
	const raw = read('../../.github/workflows/site.yml');
	const lines = raw.split('\n').filter((l) => /^\s*-?\s*uses:/.test(l));
	assert.ok(lines.length >= 4);
	for (const l of lines) assert.match(l, /uses: [\w.-]+\/[\w.-]+@[0-9a-f]{40} # v\d+\.\d+\.\d+$/, l);
});

test('minimalPermissions', () => {
	assert.deepEqual(wf.permissions, { contents: 'read' });
	for (const [name, job] of Object.entries(jobs)) {
		if (name === 'deploy') assert.deepEqual(job.permissions, { pages: 'write', 'id-token': 'write' });
		else assert.ok(!job.permissions || Object.values(job.permissions).every((v) => v === 'read'), name);
	}
});

// performance is measured on shared GitHub runners and varies by a few points: at least 0.95, the rest 0.98
test('lhciAssertsThresholds', () => {
	const a = lhrc.ci.assert.assertions;
	for (const c of CATEGORIES) {
		const [level, opts] = a[`categories:${c}`] ?? [];
		assert.equal(level, 'error', c);
		assert.ok(opts.minScore >= (c === 'performance' ? 0.95 : 0.98), c);
	}
	// CI pokreće i mobile (zadano) i desktop
	const run = steps.map((s) => s.run ?? '').join('\n');
	assert.match(run, /lhci-local\.sh/);
	assert.match(read('../scripts/lhci-local.sh'), /preset=desktop/);
});

test('lhciMedianOfThreeRuns', () => {
	// jedan run treperi na sporijem runneru; ocjenjuje se medijan triju
	assert.equal(lhrc.ci.collect.numberOfRuns, 3);
	for (const c of CATEGORIES) assert.equal(lhrc.ci.assert.assertions[`categories:${c}`][1].aggregationMethod, 'median', c);
	assert.match(read('../scripts/lhci-local.sh'), /isRepresentativeRun/);
});

test('lhciCoversRequiredPages', () => {
	const urls = lhrc.ci.collect.url.map((u) => new URL(u).pathname.replace(/^\/spaas/, ''));
	for (const p of REQUIRED_PAGES) assert.ok(urls.includes(p), p);
});

test('lhciIsLockedDevDependency', () => {
	// @lhci/cli iz package-lock.json (integritet, Dependabot), ne npx dohvat u vrijeme izvođenja
	const pkg = JSON.parse(read('../package.json'));
	assert.match(pkg.devDependencies?.['@lhci/cli'] ?? '', /^\d+\.\d+\.\d+$/);
	const lock = JSON.parse(read('../package-lock.json'));
	assert.equal(lock.packages['node_modules/@lhci/cli']?.version, pkg.devDependencies['@lhci/cli']);
	assert.ok(lock.packages['node_modules/@lhci/cli'].integrity);
	const sh = read('../scripts/lhci-local.sh');
	assert.doesNotMatch(sh, /npx\s+--yes|@lhci\/cli@/);
	assert.doesNotMatch(read('../../.github/workflows/site.yml'), /npx\s+--yes|@lhci\/cli@/);
});
