// Task 6a: korisnički help u docs/guide. Svaki vodič je u sidebaru, vodiči koji opisuju GUI imaju screenshot,
// a svaki natpis GUI-ja u vodiču (pisan **masno**) postoji u en.json, pa vodič ne opisuje nepostojeće kontrole.
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const REPO = fileURLToPath(new URL('../../', import.meta.url));
const GUIDE = join(REPO, 'docs/guide');
const guides = readdirSync(GUIDE).filter((f) => f.endsWith('.md')).map((f) => f.replace(/\.md$/, '')).sort();
const read = (name) => readFileSync(join(GUIDE, `${name}.md`), 'utf8');

/** Vodiči koji ne opisuju GUI (format repoa, izdanje, prijevodi, rad bez spaasa, razvoj). */
const NO_GUI = new Set(['repo-format', 'release', 'translations', 'manual-operation', 'where-to-run', 'development']);

const NEW_GUIDES = [
	'getting-started',
	'services',
	'domains-routes',
	'backup-restore',
	'users-access',
	'monitoring',
	'service-upgrades',
	'adopt-server',
	'nodes',
	'gui-tour',
];

/** Tekst bez ograđenih blokova koda. */
function prose(md) {
	let fence = false;
	return md
		.split('\n')
		.filter((line) => {
			if (/^\s*(```|~~~)/.test(line)) {
				fence = !fence;
				return false;
			}
			return !fence;
		})
		.join('\n');
}

/** Normalizirani natpis: mala slova, bez završnih `…`, `:` i razmaka. */
const norm = (s) => s.toLowerCase().replace(/[\s…:.]+$/u, '').replace(/\s+/g, ' ').trim();

/** Svi natpisi iz en.json; `{x}` u vrijednosti je bilo koji tekst. */
function labels() {
	const out = [];
	(function walk(o) {
		for (const v of Object.values(o)) typeof v === 'string' ? out.push(v) : walk(v);
	})(JSON.parse(readFileSync(join(REPO, 'controller/src/main/webui/src/lib/i18n/en.json'), 'utf8')));
	// `Revert to {mreza}` se u vodiču piše `Revert to …`.
	const exact = new Set(out.flatMap((v) => [norm(v), norm(v.replace(/\{\w+\}/g, '…'))]));
	const patterns = out
		.filter((v) => /\{\w+\}/.test(v) && v.replace(/\{\w+\}/g, '').replace(/[\s\p{P}]/gu, '').length >= 4)
		.map((v) => new RegExp(`^${norm(v).split(/\{\w+\}/).map((p) => p.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('.+')}$`));
	return (s) => exact.has(norm(s)) || patterns.some((re) => re.test(norm(s)));
}

test('newGuidesExist', () => {
	const missing = NEW_GUIDES.filter((g) => !guides.includes(g));
	assert.deepEqual(missing, [], 'vodiči iz Taska 6a nedostaju');
});

test('everyGuideInSidebar', () => {
	const config = readFileSync(join(REPO, 'site/astro.config.mjs'), 'utf8');
	const missing = guides.filter((g) => !config.includes(`'docs/guide/${g}'`));
	assert.deepEqual(missing, [], 'vodiči bez mjesta u sidebaru (site/astro.config.mjs)');
});

test('everyGuideHasScreenshot', () => {
	const missing = guides.filter((g) => !NO_GUI.has(g) && !/!\[[^\]]+\]\(screen:[a-z0-9-]+\)/.test(read(g)));
	assert.deepEqual(missing, [], 'vodiči koji opisuju GUI bez ![alt](screen:<id>)');
});

test('guideClaimsMatchCode', () => {
	const known = labels();
	const unknown = [];
	for (const g of guides) {
		for (const m of prose(read(g)).matchAll(/\*\*([^*]+)\*\*/g)) {
			if (!known(m[1])) unknown.push(`${g}.md: **${m[1]}**`);
		}
	}
	assert.deepEqual(unknown, [], 'masni tekst u vodičima je natpis GUI-ja i mora postojati u en.json');
});

test('labelMatcherRejectsInventedControls', () => {
	const known = labels();
	assert.ok(known('Services'));
	assert.ok(!known('Deploy everything now'));
});

test('nodeRequirementsConsistent', () => {
	// install.md i nodes.md navode iste uvjete za ostale nodeove: podržani OS i sshd s pristupom za root
	for (const g of ['install', 'nodes']) {
		const t = read(g).replace(/\s+/g, ' ');
		assert.match(t, /need only a supported operating system \(the same list as the gateway\) and sshd that lets root in/, g);
	}
});

test('upgradeGuideWarnsAboutCommentOnlyBootstrapDiff', () => {
	// komentari skripte pripreme su prevedeni (b041b55): prvo ponovno iscrtavanje daje diff samo u komentarima
	const text = read('upgrade');
	assert.match(text, /bootstrap\/<node>\.sh/);
	assert.match(text, /only comments/i);
	assert.match(text, /\*\*script pending\*\*/);
});
