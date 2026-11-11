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
