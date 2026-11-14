import { describe, expect, it } from 'vitest';
import { readFileSync, existsSync } from 'node:fs';
import { resolve } from 'node:path';

// vitest se pokreće iz korijena webui projekta
const root = process.cwd();

const appHtml = readFileSync(resolve(root, 'src/app.html'), 'utf8');

describe('favicon', () => {
	it('app.html ne upućuje na svelte logo', () => {
		expect(appHtml).not.toMatch(/svelte-logo/);
	});
	it('app.html upućuje na favicon.svg i apple-touch-icon', () => {
		expect(appHtml).toMatch(/<link rel="icon" href="%sveltekit\.assets%\/favicon\.svg" type="image\/svg\+xml"/);
		expect(appHtml).toMatch(/<link rel="apple-touch-icon" href="%sveltekit\.assets%\/apple-touch-icon\.png"/);
	});
	it('ikone postoje u static/ i nisu svelte logo', () => {
		const svg = resolve(root, 'static/favicon.svg');
		expect(existsSync(svg)).toBe(true);
		expect(readFileSync(svg, 'utf8')).not.toMatch(/svelte/);
		expect(existsSync(resolve(root, 'static/apple-touch-icon.png'))).toBe(true);
	});
});
