import { ApiError, ValidationError } from '#lib/api.ts';
import { locale } from '#lib/i18n/locale.svelte.ts';
import { t } from '#lib/i18n/t.ts';

/** Polja za App.Error bez statusa (status postavlja SvelteKit). */
export type ErrorInfo = Omit<App.Error, 'status'>;

/**
 * Prijevod koda greške poslužitelja (`greska.kod.<CODE>`) na jezik sučelja; null na hrvatskom (poruka poslužitelja je
 * već hrvatska i preciznija) i za kod bez prijevoda.
 */
export function codeText(code: string | null | undefined): string | null {
	if (!code || locale.lang === 'hr') return null;
	const key = `greska.kod.${code}`;
	const text = t(key);
	return text === key ? null : text;
}

/**
 * Tekst greške poslužitelja za korisnika. Poruke poslužitelja su hrvatske: kad jezik sučelja nije hrvatski i kod ima
 * prijevod, `text` je prijevod, a `detail` izvorna poruka; inače je `text` poruka poslužitelja, a `detail` null.
 * Kršenja (422) prevode se svako za sebe.
 */
export function apiMessage(e: ApiError): { text: string; detail: string | null } {
	if (e instanceof ValidationError && e.violations.length > 0) {
		const texts = e.violations.map((v) => codeText(v.code) ?? v.message);
		const original = e.violations.map((v) => v.message).join('; ');
		const translated = e.violations.some((v) => codeText(v.code) !== null);
		return { text: texts.join('; '), detail: translated ? original : null };
	}
	const text = codeText(e.code);
	return text ? { text, detail: e.message || null } : { text: e.message, detail: null };
}

/** Iz bilo koje bačene vrijednosti izvlači ono što stranica greške treba za objašnjenje uzroka. */
export function errorInfo(error: unknown, fallback: string): ErrorInfo {
	if (error instanceof ApiError) {
		return {
			message: apiMessage(error).text || fallback,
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
