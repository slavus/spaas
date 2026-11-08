import { api, type Status } from './api';

/** Stanje zajedničko zaglavlju i stranicama: prijavljeni korisnik i stanje gita. */
export const session = $state<{ user: string | null; status: Status | null }>({
	user: null,
	status: null
});

export async function refreshStatus(): Promise<void> {
	session.status = await api.status();
}
