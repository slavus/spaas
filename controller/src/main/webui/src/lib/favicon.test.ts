import { describe, expect, it } from 'vitest';
import appHtml from '../app.html?raw';
import faviconSvg from '../../static/favicon.svg?raw';

/** Datoteke u static/ (ključevi: /static/<ime>); sadržaj se ne učitava. */
const staticFiles = Object.keys(import.meta.glob('/static/*'));

describe('favicon', () => {
	it('app.html ne upućuje na svelte logo', () => {
		expect(appHtml).not.toMatch(/svelte-logo/);
	});
	it('app.html upućuje na favicon.svg i apple-touch-icon', () => {
		expect(appHtml).toMatch(/<link rel="icon" href="%sveltekit\.assets%\/favicon\.svg" type="image\/svg\+xml"/);
		expect(appHtml).toMatch(/<link rel="apple-touch-icon" href="%sveltekit\.assets%\/apple-touch-icon\.png"/);
	});
	it('ikone postoje u static/ i nisu svelte logo', () => {
		expect(staticFiles).toContain('/static/favicon.svg');
		expect(faviconSvg).not.toMatch(/svelte/);
		expect(staticFiles).toContain('/static/apple-touch-icon.png');
	});
});
