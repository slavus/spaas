import { describe, expect, it } from 'vitest';
import hrTree from './hr.json';
import type { Tree } from './locale.svelte.ts';

/** Izvorni kod GUI-ja (bez testova) kao tekst. */
const sources = Object.entries(
	import.meta.glob<string>(['/src/**/*.svelte', '/src/**/*.ts', '!/src/**/*.test.ts'], {
		query: '?raw',
		import: 'default',
		eager: true
	})
).map(([, s]) => s);

/** CLDR sufiksi množine; osnovni ključ je `other`. */
const PLURAL = /_(zero|one|two|few|many)$/;

/** Prefiksi ključeva koji se slažu u kodu (npr. iz koda greške s poslužitelja), pa ih statička pretraga ne vidi. */
const DYNAMIC_PREFIXES = ['greska.kod.', 'paleta.vrsta.', 'postavke.kartica'];

/** Ključevi koje koristi samo test (npr. primjer množine u `i18n.test.ts`). */
const TEST_ONLY = new Set(['pregled.nadogradnje']);

function keys(tree: Tree, prefix = ''): string[] {
	return Object.entries(tree).flatMap(([k, v]) =>
		typeof v === 'string' ? [prefix + k] : keys(v, `${prefix}${k}.`)
	);
}

describe('catalog keys', () => {
	it('noUnusedKeys', () => {
		const text = sources.join('\n');
		// prefiks svakog template literala do prvog `${` (npr. `backup.nacini.${m}.naslov` → `backup.nacini.`)
		const templatePrefixes = [...text.matchAll(/`([a-zA-Z0-9_.]+)\$\{/g)].map((m) => m[1]).filter((p) => p.includes('.'));
		// pomoćnici s prefiksom i vrijednošću, npr. `tr('tajne.vrsta', f.kind, 'other')`
		const helperPrefixes = [...text.matchAll(/\btr\(\s*'([a-zA-Z0-9_.]+)'/g)].map((m) => m[1] + '.');
		const prefixes = [...DYNAMIC_PREFIXES, ...templatePrefixes, ...helperPrefixes];
		const used = (key: string) =>
			text.includes(`'${key}'`) ||
			text.includes(`"${key}"`) ||
			text.includes(`\`${key}\``) ||
			prefixes.some((p) => key.startsWith(p));
		const unused = [...new Set(keys(hrTree as Tree).map((k) => k.replace(PLURAL, '')))].filter((k) => !used(k) && !TEST_ONLY.has(k));
		expect(unused).toEqual([]);
	});
});
