import { describe, expect, it } from 'vitest';
import { readFileSync } from 'node:fs';

const tokens = readFileSync('src/lib/styles/tokens.css', 'utf8');

/** Komponente GUI-ja kao tekst: koje vrste tekstualnih polja stvarno koriste. */
const components = import.meta.glob<string>('/src/**/*.svelte', { query: '?raw', import: 'default', eager: true });
const TEXTLIKE = ['text', 'password', 'number', 'email', 'url', 'search', 'tel'];

describe('stil polja za unos', () => {
	it('svaka tekstualna vrsta polja iz komponenti ima zajednički stil iz tokens.css (npr. type=email)', () => {
		const used = new Set<string>();
		for (const src of Object.values(components)) {
			for (const m of src.matchAll(/<input\b[^>]*\btype="([a-z]+)"/g)) if (TEXTLIKE.includes(m[1])) used.add(m[1]);
		}
		expect(used.has('email')).toBe(true);
		const rule = tokens.slice(0, tokens.indexOf('{', tokens.indexOf("input[type='text']")));
		for (const type of used) expect(rule, type).toContain(`input[type='${type}']`);
	});
});
