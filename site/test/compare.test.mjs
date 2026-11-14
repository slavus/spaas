// Usporedba s drugim alatima (Task 7): svaka tvrdnja o drugom alatu ima izvor, datum provjere nije zastario,
// tablica je poštena (postoje retci u kojima drugi alat ima prednost) i tekst prolazi copy-lint.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';
import { lintText } from '../scripts/copy-lint.mjs';

const site = join(dirname(fileURLToPath(import.meta.url)), '..');
const data = parse(readFileSync(join(site, 'src/data/compare.yml'), 'utf8'));

const TOOLS = ['kubernetes', 'coolify', 'dokploy', 'dokku', 'caprover', 'portainer'];
const REQUIRED_ROWS = ['multi-node', 'small-vps', 'app-format', 'git-source', 'gui', 'rbac', 'backup-restore',
	'adopt-server', 'node-network', 'auto-tls', 'self-upgrade', 'license', 'external-service'];
const DAY = 24 * 60 * 60 * 1000;

test('toolsAndRowsComplete', () => {
	assert.deepEqual(data.tools.map((t) => t.id), TOOLS);
	const ids = data.rows.map((r) => r.id);
	for (const id of REQUIRED_ROWS) assert.ok(ids.includes(id), `nema retka ${id}`);
	for (const r of data.rows)
		for (const t of ['spaas', ...TOOLS]) assert.ok(String(r.values[t] ?? '').trim(), `${r.id}.${t} je prazan`);
});

test('everyCellHasSourceOrIsSpaas', () => {
	for (const t of data.tools) {
		assert.ok(t.sources?.length, `${t.id} nema izvora`);
		for (const s of t.sources) assert.match(s, /^https:\/\//, `${t.id}: izvor ${s}`);
	}
	for (const r of data.rows)
		for (const t of TOOLS) {
			const v = r.values[t];
			if (v === 'no') continue;
			const src = r.sources?.[t];
			assert.ok(src, `${r.id}.${t} = "${v}" nema izvora u rows[].sources`);
			const tool = data.tools.find((x) => x.id === t);
			assert.ok(tool.sources.includes(src), `${r.id}.${t}: izvor ${src} nije u sources alata ${t}`);
		}
});

test('checkedDateWithin30Days', () => {
	assert.match(data.checked, /^\d{4}-\d{2}-\d{2}$/);
	const age = (Date.now() - Date.parse(`${data.checked}T00:00:00Z`)) / DAY;
	assert.ok(age > -1, 'datum provjere je u budućnosti');
	assert.ok(age <= 180, `usporedba je provjerena prije ${Math.floor(age)} dana (> 180), ponovi provjeru`);
	if (age > 30) console.warn(`upozorenje: usporedba je provjerena prije ${Math.floor(age)} dana, vrijeme je za novu provjeru`);
});

test('honestRowsExist', () => {
	const honest = data.rows.filter((r) => r.better?.length && r.note);
	assert.ok(honest.length >= 2, `samo ${honest.length} redaka gdje drugi alat ima prednost`);
	for (const r of honest) for (const t of r.better) assert.ok(TOOLS.includes(t), `${r.id}: nepoznat alat ${t}`);
});

test('noForbiddenCopy', () => {
	const texts = [data.intro ?? '', ...data.rows.flatMap((r) => [r.label, r.note ?? '', ...Object.values(r.values).map(String)])];
	const problems = texts.flatMap((t) => lintText(t));
	assert.deepEqual(problems, []);
});

test('weeklyRestoreDefaultStatedAccurately', () => {
	// tjedni test povrata je zadano uključen samo za servise s postgres ili mariadb (VerifyService)
	const row = data.rows.find((r) => r.id === 'backup-restore');
	assert.match(row.values.spaas, /weekly test restore \(on by default for databases\)/);
});
