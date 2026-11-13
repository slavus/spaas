/** Kratka obavijest (mockup `toast`): naslov, neobavezan detalj i vrsta. */
export interface Toast {
	id: number;
	title: string;
	detail?: string;
	kind: 'ok' | 'warn' | 'err';
}

/** Najviše vidljivih obavijesti. */
export const MAX_TOASTS = 4;
/** `ok` i `warn` nestaju nakon ovoliko ms; `err` ostaje dok ga korisnik ne zatvori. */
export const TOAST_MS = 5000;

export const toasts = $state<{ list: Toast[] }>({ list: [] });

const timers = new Map<number, ReturnType<typeof setTimeout>>();
let seq = 0;

/** Zatvara obavijest (gumb na obavijesti ili istek vremena). */
export function dismiss(id: number): void {
	clearTimeout(timers.get(id));
	timers.delete(id);
	toasts.list = toasts.list.filter((x) => x.id !== id);
}

/**
 * Prikazuje obavijest. Uz više od {@link MAX_TOASTS} prvo nestaje najstarija `ok` ili `warn`, a tek kad su sve
 * greške, najstarija greška.
 */
export function toast(title: string, detail?: string, kind: Toast['kind'] = 'ok'): void {
	const id = ++seq;
	toasts.list = [...toasts.list, { id, title, ...(detail ? { detail } : {}), kind }];
	while (toasts.list.length > MAX_TOASTS) {
		const victim = toasts.list.find((x) => x.kind !== 'err') ?? toasts.list[0];
		dismiss(victim.id);
	}
	if (kind !== 'err') timers.set(id, setTimeout(() => dismiss(id), TOAST_MS));
}

/** Uklanja sve obavijesti (odjava, testovi). */
export function clearToasts(): void {
	for (const id of [...timers.keys()]) dismiss(id);
	toasts.list = [];
}
