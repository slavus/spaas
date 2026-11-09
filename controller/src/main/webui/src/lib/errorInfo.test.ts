import { describe, expect, it } from 'vitest';
import { ApiError } from '#lib/api.ts';
import { errorInfo, pick } from '#lib/errorInfo.ts';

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
});
