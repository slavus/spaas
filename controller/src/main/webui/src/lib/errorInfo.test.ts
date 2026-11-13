import { afterEach, describe, expect, it } from 'vitest';
import { ApiError, ConflictError, describe as describeError, ForbiddenError, ValidationError } from '#lib/api.ts';
import { apiMessage, errorInfo, pick } from '#lib/errorInfo.ts';
import { addCatalog, locale } from '#lib/i18n/locale.svelte.ts';
import en from '#lib/i18n/en.json';
import type { Tree } from '#lib/i18n/locale.svelte.ts';

afterEach(() => {
	locale.lang = 'hr';
});

describe('errorInfo', () => {
	it('API greška nosi status, poruku i oznaku u logu', () => {
		const e = errorInfo(new ApiError(500, 'Neočekivana greška (NullPointerException): x', 'abc123'), 'Internal Error');
		expect(e).toMatchObject({ kind: 'api', apiStatus: 500, errorId: 'abc123' });
		expect(e.message).toContain('NullPointerException');
	});

	it('neuspjelo učitavanje modula je kind=modul', () => {
		const e = errorInfo(new TypeError('Failed to fetch dynamically imported module: http://x/12.js'), 'Internal Error');
		expect(e.kind).toBe('modul');
		expect(e.detail).toContain('12.js');
	});

	it('mrežna greška fetcha je kind=mreza', () => {
		expect(errorInfo(new TypeError('Failed to fetch'), 'Internal Error').kind).toBe('mreza');
	});

	it('ostale iznimke su kind=kod s imenom i porukom', () => {
		const e = errorInfo(new RangeError('loš indeks'), 'Internal Error');
		expect(e.kind).toBe('kod');
		expect(e.detail).toContain('RangeError: loš indeks');
	});

	it('pick bira iz popisa', () => {
		expect(pick(['a', 'b', 'c'], () => 0.99)).toBe('c');
		expect(pick(['a', 'b', 'c'], () => 0)).toBe('a');
	});

	describe('apiMessage', () => {
		it('hrServerMessageWithoutDetail', () => {
			const e = new ApiError(404, 'Korisnik ne postoji', null, 'USER_NOT_FOUND');
			expect(apiMessage(e)).toEqual({ text: 'Korisnik ne postoji', detail: null });
		});

		it('translatedCodeWithCroatianDetail', () => {
			addCatalog('en', en as Tree);
			locale.lang = 'en';
			const e = new ApiError(404, 'Korisnik ne postoji', null, 'USER_NOT_FOUND');
			expect(apiMessage(e)).toEqual({ text: 'The user does not exist.', detail: 'Korisnik ne postoji' });
			// 403 i 409 nose kod u podklasi
			expect(apiMessage(new ForbiddenError('Samo za čitanje', 'VIEW_AS_READ_ONLY', null)).text).toBe('“View as” mode is read only.');
			expect(apiMessage(new ConflictError('Servis je zauzet', null, 'SERVICE_BUSY')).detail).toBe('Servis je zauzet');
			// opisna poruka uz prijevod: tekst i hrvatski detalj
			expect(describeError(e)).toBe('Error: The user does not exist. (Korisnik ne postoji)');
		});

		it('unknownCodeKeepsServerMessage', () => {
			addCatalog('en', en as Tree);
			locale.lang = 'en';
			expect(apiMessage(new ApiError(422, 'Nešto novo', null, 'NEPOZNAT_KOD'))).toEqual({ text: 'Nešto novo', detail: null });
			expect(apiMessage(new ApiError(500, 'Greška na kontroleru: x'))).toEqual({ text: 'Greška na kontroleru: x', detail: null });
		});

		it('violationsTranslatedOneByOne', () => {
			addCatalog('en', en as Tree);
			locale.lang = 'en';
			const e = new ValidationError('', [
				{ code: 'DOMAIN_INVALID', container: null, message: 'Domena x nije ispravna' },
				{ code: 'NEPOZNAT', container: 'app', message: 'Nešto drugo' }
			]);
			expect(apiMessage(e)).toEqual({
				text: 'The domain is not valid.; Nešto drugo',
				detail: 'Domena x nije ispravna; Nešto drugo'
			});
			locale.lang = 'hr';
			expect(apiMessage(e)).toEqual({ text: 'Domena x nije ispravna; Nešto drugo', detail: null });
		});
	});
});
