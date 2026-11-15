// Task 6b: primjeri i reference. Generirane reference (kodovi grešaka, install.sh, polja yml datoteka) pokrivaju sve iz
// koda, ručno pisane (spaas init) prate zastavice iz Jave, a primjeri imaju compose koji prolazi `docker compose config`
// i poslužitelje (uloga i veličina, bez cijena) samo iz src/data/servers.yml.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';
import {
	REFERENCE_DIR,
	errorCodes,
	errorCodesPage,
	helpFlags,
	installPage,
	repoFields,
	repoFieldPage,
	tableKeys,
} from '../scripts/gen-reference.mjs';

const SITE = fileURLToPath(new URL('../', import.meta.url));
const REPO = join(SITE, '..');
const EXAMPLES_DIR = join(SITE, 'src/content/docs/examples');
/** Redom od jednostavnog prema složenom (sidebar.order u frontmatteru). */
const EXAMPLES = ['one-server', 'add-a-worker', 'dedicated-gateway', 'small-business-setup', 'web-app-with-domain',
	'garage', 'backup-and-restore', 'adopt-existing-server'];
const REFERENCES = ['install-sh', 'spaas-init', 'cluster-yml', 'node-yml', 'app-yml', 'error-codes',
	'ports-and-firewall', 'environment'];
const { servers } = parse(readFileSync(join(SITE, 'src/data/servers.yml'), 'utf8'));
const readExample = (name) => readFileSync(join(EXAMPLES_DIR, `${name}.mdx`), 'utf8');

test('pagesExist', () => {
	for (const n of EXAMPLES) assert.ok(existsSync(join(EXAMPLES_DIR, `${n}.mdx`)), `nema primjera ${n}`);
	const hand = ['spaas-init', 'ports-and-firewall', 'environment'];
	for (const n of hand) assert.ok(existsSync(join(REFERENCE_DIR, `${n}.mdx`)), `nema reference ${n}`);
	for (const dir of [EXAMPLES_DIR, REFERENCE_DIR]) assert.ok(existsSync(join(dir, 'index.mdx')), `${dir}: nema index.mdx`);
	const index = readFileSync(join(REFERENCE_DIR, 'index.mdx'), 'utf8');
	for (const n of REFERENCES) assert.match(index, new RegExp(`/spaas/reference/${n}/`), `index reference: ${n}`);
});

test('errorCodesComplete', () => {
	const codes = errorCodes();
	assert.ok(codes.length > 300, `premalo kodova: ${codes.length}`);
	const rows = tableKeys(errorCodesPage());
	const missing = codes.filter((c) => !(rows.get(c) ?? '').trim());
	assert.deepEqual(missing, [], 'kodovi bez retka s engleskim tekstom');
	assert.deepEqual([...rows.keys()].filter((c) => !codes.includes(c)), [], 'retci bez koda u error-codes.txt');
});

test('installFlagsComplete', () => {
	const flags = helpFlags();
	assert.ok(flags.length >= 10, `premalo zastavica: ${flags}`);
	const rows = tableKeys(installPage(), (cell) => cell.match(/--[a-z][a-z0-9-]+/)?.[0]);
	assert.deepEqual(flags.filter((f) => !(rows.get(f) ?? '').trim()), [], 'zastavice iz --help bez opisa');
	assert.deepEqual([...rows.keys()].filter((f) => !flags.includes(f)), [], 'opisane zastavice kojih nema u skripti');
});

test('initFlagsComplete', () => {
	const java = readFileSync(join(REPO, 'controller/src/main/java/net/slavus/spaas/init/InitOptions.java'), 'utf8');
	const flags = [...java.match(/FLAGS = Set\.of\(([^)]*)\)/)[1].matchAll(/"(--[a-z-]+)"/g)].map((m) => m[1]).sort();
	assert.ok(flags.length >= 10);
	const page = readFileSync(join(REFERENCE_DIR, 'spaas-init.mdx'), 'utf8');
	const documented = [...new Set([...page.matchAll(/`(--[a-z][a-z0-9-]+)/g)].map((m) => m[1]))].sort();
	assert.deepEqual(documented, flags);
});

test('repoFieldsComplete', () => {
	for (const [file, section] of [['cluster-yml', 'cluster.yml'], ['node-yml', 'nodes/<node>.yml'], ['app-yml', 'app.yml']]) {
		const fields = repoFields(section);
		assert.ok(fields.length >= 5, `${section}: premalo polja`);
		const rows = tableKeys(repoFieldPage(file));
		assert.deepEqual(fields.filter((f) => !rows.has(f)), [], `${file}: polja bez retka`);
	}
});

/** Blokovi ```yaml koji su compose datoteke (imaju `services:`). */
const composeBlocks = (text) =>
	[...text.matchAll(/^( *)```ya?ml[^\n]*\n([\s\S]*?)^\1```/gm)]
		.map((m) => m[2].split('\n').map((l) => l.slice(m[1].length)).join('\n'))
		.filter((y) => /^services:/m.test(y));

function dockerCompose() {
	try {
		execFileSync('docker', ['compose', 'version'], { stdio: 'ignore' });
		return true;
	} catch {
		return false;
	}
}

test('examplesUseRealCompose', (t) => {
	const blocks = EXAMPLES.flatMap((n) => composeBlocks(readExample(n)).map((y) => [n, y]));
	assert.ok(blocks.length >= EXAMPLES.length - 2, `premalo compose isječaka: ${blocks.length}`);
	if (!dockerCompose()) {
		t.skip('docker compose nije dostupan: compose isječci nisu provjereni');
		return;
	}
	for (const [name, yml] of blocks) {
		const dir = mkdtempSync(join(tmpdir(), 'spaas-example-'));
		try {
			writeFileSync(join(dir, 'compose.yml'), yml);
			writeFileSync(join(dir, '.env'), '');
			execFileSync('docker', ['compose', '-f', join(dir, 'compose.yml'), 'config', '-q'], {
				cwd: dir,
				stdio: 'pipe',
				env: { ...process.env, domain: 'example.com' },
			});
		} catch (e) {
			assert.fail(`${name}: docker compose config: ${e.stderr ?? e.message}`);
		} finally {
			rmSync(dir, { recursive: true, force: true });
		}
	}
});

test('examplesServersFromData', () => {
	const names = new Set(servers.map((n) => n.name));
	for (const n of EXAMPLES) {
		const text = readExample(n);
		const m = text.match(/<Servers\s+servers=\{\[([^\]]*)\]\}/);
		assert.ok(m, `${n}: nema <Servers servers={[…]} />`);
		const used = [...m[1].matchAll(/'([^']+)'/g)].map((x) => x[1]);
		assert.ok(used.length > 0 && used.every((u) => names.has(u)), `${n}: poslužitelji ${used} nisu u servers.yml`);
		// bez cijena: preporuke pružatelja su samo u where-to-run.md
		assert.doesNotMatch(text, /€\s?\d|\d\s?€|\$\s?\d|\bEUR\b|\bUSD\b|per month|\bHetzner\b|\bnetcup\b/i, `${n}: cijena ili pružatelj`);
	}
});

test('examplesOrderedSimpleToComplex', () => {
	const order = EXAMPLES.map((n) => Number(readExample(n).match(/\n\s+order:\s*(\d+)/)?.[1]));
	assert.deepEqual(order, EXAMPLES.map((_, i) => i + 1));
});

test('examplesHaveSections', () => {
	for (const n of EXAMPLES) {
		const text = readExample(n);
		for (const h of ['## Goal', '## Servers', '## Steps', '## What you get'])
			assert.ok(text.includes(`\n${h}\n`), `${n}: nema odjeljka ${h}`);
		assert.match(text, /<Screen id="[a-z0-9-]+"/, `${n}: nema screenshota`);
	}
});

test('generatedPagesAreFresh', () => {
	// build ih piše (npm run gen:reference); ako postoje, moraju odgovarati izvoru
	for (const [file, page] of [['error-codes', errorCodesPage()], ['install-sh', installPage()],
		['cluster-yml', repoFieldPage('cluster-yml')]]) {
		const p = join(REFERENCE_DIR, `${file}.md`);
		if (existsSync(p)) assert.equal(readFileSync(p, 'utf8'), page, `${file}.md je zastario`);
	}
	assert.ok(readdirSync(REFERENCE_DIR).length > 0);
});
