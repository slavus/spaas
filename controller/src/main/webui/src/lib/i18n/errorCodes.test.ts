import { describe, expect, it } from 'vitest';
import list from './error-codes.txt?raw';
import type { Tree } from './locale.svelte.ts';

/** Katalozi hr i en (en još ne mora postojati dok se piše; tada test pada). */
const files = import.meta.glob<Tree>(['./hr.json', './en.json'], { import: 'default', eager: true });

/** Kodovi grešaka poslužitelja (popis brani Java `ErrorCodesTest`). */
const CODES = list
	.split('\n')
	.map((l) => l.trim())
	.filter((l) => l && !l.startsWith('#'));

function kod(tree: Tree | undefined): Record<string, unknown> {
	const greska = tree?.greska;
	const k = typeof greska === 'object' ? greska.kod : undefined;
	return typeof k === 'object' ? k : {};
}

describe('errorCodes', () => {
	it('everyCodeTranslatedInHrAndEn', () => {
		expect(CODES.length).toBeGreaterThan(100);
		expect([...CODES].sort()).toEqual(CODES);
		for (const lang of ['hr', 'en']) {
			const k = kod(files[`./${lang}.json`]);
			const missing = CODES.filter((c) => typeof k[c] !== 'string' || !(k[c] as string).trim());
			expect(missing, lang).toEqual([]);
			// nema prijevoda za kodove kojih poslužitelj više nema
			expect(Object.keys(k).filter((c) => !CODES.includes(c)), lang).toEqual([]);
		}
	});
});
