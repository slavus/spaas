// contrastAA: parovi semantičkih tokena iz src/styles/tokens.css u oba načina (WCAG 2.x omjer).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';

const css = readFileSync(new URL('../src/styles/tokens.css', import.meta.url), 'utf8');

/** Varijable iz bloka sa zadanim selektorom. */
function block(selector) {
	const start = css.indexOf(`${selector} {`);
	assert.ok(start >= 0, `nema bloka ${selector}`);
	const body = css.slice(start, css.indexOf('}', start));
	return Object.fromEntries([...body.matchAll(/(--[\w-]+):\s*(#[0-9a-f]{6})\s*;/gi)].map((m) => [m[1], m[2]]));
}

const luminance = (hex) => {
	const [r, g, b] = [1, 3, 5].map((i) => {
		const c = parseInt(hex.slice(i, i + 2), 16) / 255;
		return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
	});
	return 0.2126 * r + 0.7152 * g + 0.0722 * b;
};
export const ratio = (a, b) => {
	const [x, y] = [luminance(a), luminance(b)].sort((p, q) => q - p);
	return (x + 0.05) / (y + 0.05);
};

const dark = block(':root');
const light = { ...dark, ...block(":root[data-theme='light']") };

// [tekst, podloga, minimum]
const PAIRS = [
	['--site-text', '--site-bg', 4.5],
	['--site-text', '--site-panel', 4.5],
	['--site-text', '--site-code-bg', 4.5],
	['--site-muted', '--site-bg', 4.5],
	['--site-muted', '--site-panel', 4.5],
	['--site-link', '--site-bg', 4.5],
	['--site-link', '--site-panel', 4.5],
	['--site-on-accent', '--site-accent', 4.5],
	['--site-bg', '--site-link', 4.5], // aktivna stavka bočne trake: podloga u boji poveznice
];

test('ratioMatchesWcag', () => {
	assert.equal(ratio('#000000', '#ffffff').toFixed(1), '21.0');
	assert.ok(ratio('#66717e', '#dde1e5') < 4.5); // zato svijetli način ne koristi --mu na --bg
});

for (const [mode, vars] of [['dark', dark], ['light', light]]) {
	test(`contrastAA ${mode}`, () => {
		const fails = PAIRS.filter(([fg, bg, min]) => ratio(vars[fg], vars[bg]) < min).map(
			([fg, bg]) => `${fg} ${vars[fg]} na ${bg} ${vars[bg]}: ${ratio(vars[fg], vars[bg]).toFixed(2)}`,
		);
		assert.deepEqual(fails, []);
	});
}

test('orangeOnScreen', () => {
	// narančasta na tamnom ekranu (terminal, LED) i u svijetlom i u tamnom načinu
	assert.ok(ratio(dark['--or'], dark['--scr']) >= 4.5);
	assert.ok(ratio(dark['--scrmu'], dark['--scr']) >= 4.5);
});
