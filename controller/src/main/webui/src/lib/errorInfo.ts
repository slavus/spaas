import { ApiError } from '#lib/api.ts';

/** Polja za App.Error bez statusa (status postavlja SvelteKit). */
export type ErrorInfo = Omit<App.Error, 'status'>;

/** Iz bilo koje bačene vrijednosti izvlači ono što stranica greške treba za objašnjenje uzroka. */
export function errorInfo(error: unknown, fallback: string): ErrorInfo {
	if (error instanceof ApiError) {
		return {
			message: error.message || fallback,
			kind: 'api',
			apiStatus: error.status,
			detail: error.message,
			errorId: error.errorId ?? undefined
		};
	}
	const e = error instanceof Error ? error : null;
	const msg = e?.message ?? String(error ?? '');
	if (/dynamically imported module|Importing a module script failed|error loading dynamically imported/i.test(msg)) {
		return { message: fallback, kind: 'modul', detail: msg };
	}
	if (e instanceof TypeError && /fetch|network/i.test(msg)) {
		return { message: fallback, kind: 'mreza', detail: msg };
	}
	const firstFrame = e?.stack?.split('\n').find((l) => l.trim().startsWith('at ') || l.includes('@'));
	return {
		message: fallback,
		kind: 'kod',
		detail: [e ? `${e.name}: ${msg}` : msg, firstFrame?.trim()].filter(Boolean).join('\n')
	};
}

/** Nasumična dosjetka; `rnd` je zamjenjiv radi testova. */
export function pick<T>(items: readonly T[], rnd: () => number = Math.random): T {
	return items[Math.floor(rnd() * items.length) % items.length];
}
