import type { Me } from './access';
import { api, type Status } from './api';

/**
 * Stanje zajedničko zaglavlju i stranicama: prijavljeni korisnik s pravima (`/api/auth/me`) i stanje gita.
 * `viewAsLabel`: opis gledanog korisnika za banner „prikaži kao“ (izvor i uloge), poznat kad je način uključen
 * iz izbornika ove kartice preglednika.
 */
export const session = $state<{ me: Me | null; status: Status | null; viewAsLabel: string | null }>({
	me: null,
	status: null,
	viewAsLabel: null
});

export async function refreshStatus(): Promise<void> {
	session.status = await api.status();
}

/** Koliko često zaglavlje osvježava stanje sinkronizacije (watcher dohvaća svakih 60 s). */
export const SYNC_REFRESH_MS = 45_000;

/**
 * Osvježava samo stanje sinkronizacije (`syncedAt`, `repoError`, `driftError`) iz `/api/status`. `head` i ostatak
 * ostaju: obrasci ga koriste kao `expectedHead`, pa ne smije skočiti ispod korisnika. Greška se zanemaruje.
 */
export async function refreshSync(): Promise<void> {
	try {
		const s = await api.status();
		if (!session.status || !s) return;
		session.status = { ...session.status, syncedAt: s.syncedAt, repoError: s.repoError, driftError: s.driftError };
	} catch {
		// sljedeći krug pokušava ponovno; zaglavlje dotad pokazuje zadnje poznato
	}
}

/**
 * Nova prava prijavljenog korisnika nakon izmjene koja ga može pogoditi (vlastite dodjele, uloge, LDAP mapiranja,
 * kartica Pristup), da sučelje ne nudi ono što više ne smije ili sakrije ono što sada smije. Greška se zanemaruje:
 * zaglavlje ionako učitava `/me` pri sljedećoj navigaciji.
 */
export async function refreshMe(): Promise<void> {
	try {
		const me = await api.me();
		if (me && typeof me.username === 'string') session.me = me;
	} catch {
		// prava ostaju dosadašnja; kontroler ionako provjerava svaki poziv
	}
}
