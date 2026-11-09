import type { CatalogEntry } from './api';

/**
 * Pravila kataloga predložaka u GUI-ju; ista pravila (i stroža) provjerava kontroler (CatalogSource, CatalogService).
 */

const NAME = /^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$/;
const COMMIT = /^[0-9a-f]{40}$/;
const TAG = /^[A-Za-z0-9][A-Za-z0-9._+-]{0,99}$/;
const SHORT_COMMIT = /^(?=.*[a-f])[0-9a-f]{6,39}$/;

/** Ključ poruke (hr.json) za neispravan izvor ili null. */
export function sourceProblem(name: string, url: string, ref: string): string | null {
	if (!NAME.test(name.trim())) return 'katalog.greskaIme';
	if (!httpsUrl(url.trim())) return 'katalog.greskaUrl';
	const r = ref.trim();
	if (!COMMIT.test(r) && (!TAG.test(r) || r.includes('..') || r.endsWith('.lock') || r === 'HEAD' || SHORT_COMMIT.test(r)))
		return 'katalog.greskaRef';
	return null;
}

function httpsUrl(url: string): boolean {
	if (!url || /[\s\x00-\x1f\x7f]/.test(url)) return false;
	let u: URL;
	try {
		u = new URL(url);
	} catch {
		return false;
	}
	return u.protocol === 'https:' && !!u.hostname && !u.username && !u.password && !u.search && !u.hash;
}

export type EntryState = 'invalid' | 'local' | 'update' | 'installed' | 'otherCatalog' | 'available';

/** Stanje unosa prema repou klastera (za oznaku i gumb). */
export function entryState(e: CatalogEntry, catalog: string): EntryState {
	if (e.error) return 'invalid';
	if (e.localTemplate) return 'local';
	if (e.installedVersion !== null) {
		if (e.installedFrom !== catalog) return 'otherCatalog';
		return e.updateAvailable ? 'update' : 'installed';
	}
	return 'available';
}

/** Ključ poruke zašto se unos ne može vendorati ili null. */
export function vendorBlocked(e: CatalogEntry, allowDraft: boolean): string | null {
	if (e.error) return 'katalog.neispravan';
	if (e.localTemplate) return 'katalog.vlastiti';
	if (e.status === 'draft' && !allowDraft) return 'katalog.trebaNacrt';
	return null;
}
