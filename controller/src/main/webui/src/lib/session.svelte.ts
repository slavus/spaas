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
