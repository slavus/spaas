// npm run i18n:missing — ispiše ključeve koji pojedinom katalogu fale u odnosu na hr.json (uz oblike množine po
// Intl.PluralRules jezika) i ključeve viška. Izlazni kod 1 kad nešto fali ili je višak.
import { existsSync, readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const dir = join(dirname(fileURLToPath(import.meta.url)), '..', 'src', 'lib', 'i18n');
const PLURAL = /_(zero|one|two|few|many)$/;

/** Kodovi i lokali jezika iz languages.ts (isti izvor kao GUI). */
const languages = [...readFileSync(join(dir, 'languages.ts'), 'utf8').matchAll(/code: '(\w+)'[^}]*?locale: '([^']+)'/g)].map(
	(m) => ({ code: m[1], locale: m[2] })
);

function flatten(tree, prefix = '', out = new Map()) {
	for (const [k, v] of Object.entries(tree)) {
		if (typeof v === 'string') out.set(prefix + k, v);
		else flatten(v, `${prefix}${k}.`, out);
	}
	return out;
}

const hr = flatten(JSON.parse(readFileSync(join(dir, 'hr.json'), 'utf8')));
const bases = [...hr.keys()].filter((k) => !PLURAL.test(k));
const pluralBases = new Set([...hr.keys()].filter((k) => PLURAL.test(k)).map((k) => k.replace(PLURAL, '')));

let problems = 0;
for (const { code, locale } of languages) {
	const file = join(dir, `${code}.json`);
	if (!existsSync(file)) {
		console.log(`${code}: nema kataloga (${code}.json)`);
		problems++;
		continue;
	}
	const cat = flatten(JSON.parse(readFileSync(file, 'utf8')));
	const cats = new Intl.PluralRules(locale).resolvedOptions().pluralCategories.filter((c) => c !== 'other');
	const want = new Set([...bases, ...[...pluralBases].flatMap((b) => cats.map((c) => `${b}_${c}`))]);
	const missing = [...want].filter((k) => !cat.has(k));
	const extra = [...cat.keys()].filter((k) => !want.has(k));
	if (!missing.length && !extra.length) continue;
	problems++;
	console.log(`${code}: ${missing.length} nedostaje, ${extra.length} viška`);
	for (const k of missing) console.log(`  - ${k}`);
	for (const k of extra) console.log(`  + ${k}`);
}
if (problems === 0) console.log(`svih ${languages.length} kataloga ima sve ključeve`);
process.exit(problems ? 1 : 0);
