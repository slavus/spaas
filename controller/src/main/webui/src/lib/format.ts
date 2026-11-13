import { locale, localeOf } from './i18n/locale.svelte.ts';

/** Lokal za `Intl` prema jeziku sučelja (čita `locale.lang`, pa je reaktivan u predlošcima). */
export function currentLocale(): string {
	return localeOf(locale.lang);
}

const cache = new Map<string, Intl.DateTimeFormat | Intl.NumberFormat | Intl.RelativeTimeFormat>();

function cached<T extends Intl.DateTimeFormat | Intl.NumberFormat | Intl.RelativeTimeFormat>(
	kind: string,
	opts: object,
	make: (loc: string) => T
): T {
	const loc = currentLocale();
	const key = `${kind}|${loc}|${JSON.stringify(opts)}`;
	let f = cache.get(key) as T | undefined;
	if (!f) {
		f = make(loc);
		cache.set(key, f);
	}
	return f;
}

/** `Intl.DateTimeFormat` za jezik sučelja, keširan po lokalu i opcijama. */
export function dateFmt(opts: Intl.DateTimeFormatOptions): Intl.DateTimeFormat {
	return cached('d', opts, (loc) => new Intl.DateTimeFormat(loc, opts));
}

/** `Intl.NumberFormat` za jezik sučelja, keširan po lokalu i opcijama. */
export function numFmt(opts: Intl.NumberFormatOptions): Intl.NumberFormat {
	return cached('n', opts, (loc) => new Intl.NumberFormat(loc, opts));
}

const DATE_TIME: Intl.DateTimeFormatOptions = {
	day: 'numeric',
	month: 'numeric',
	year: 'numeric',
	hour: '2-digit',
	minute: '2-digit'
};
const DATE_ONLY: Intl.DateTimeFormatOptions = { day: 'numeric', month: 'numeric', year: 'numeric' };

/** Datum i vrijeme na jeziku sučelja; neispravan ulaz vraća se nepromijenjen. */
export function when(iso: string | null | undefined): string {
	if (!iso) return '';
	const d = new Date(iso);
	return Number.isNaN(d.getTime()) ? iso : dateFmt(DATE_TIME).format(d);
}

/**
 * Datum bez vremena na jeziku sučelja (npr. `keepUntil` iz `LocalDate`). `YYYY-MM-DD` se čita kao kalendarski dan,
 * bez pomaka vremenske zone; neispravan ulaz vraća se nepromijenjen.
 */
export function day(iso: string | null | undefined): string {
	if (!iso) return '';
	const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(iso);
	const d = m ? new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3])) : new Date(iso);
	return Number.isNaN(d.getTime()) ? iso : dateFmt(DATE_ONLY).format(d);
}

/** Broj na jeziku sučelja; `digits` je najveći broj decimala (bez njega zadano za `Intl`, do 3). */
export function num(n: number, digits?: number): string {
	return numFmt(digits === undefined ? {} : { maximumFractionDigits: digits }).format(n);
}

/** Postotak (`n` od 0 do 100): ispod 10 jedna decimala („0,4 %“, „0.4%“), inače cijeli. */
export function pct(n: number): string {
	return numFmt({ style: 'percent', maximumFractionDigits: Math.abs(n) < 10 ? 1 : 0 }).format(n / 100);
}

const UNITS = ['B', 'K', 'M', 'G', 'T'];

/** Bajtovi u binarnim jedinicama (K, M, G, T = 1024): „512 M“, „1,5 G“. */
export function bytes(n: number): string {
	let x = Math.abs(n);
	let i = 0;
	while (x >= 1024 && i < UNITS.length - 1) {
		x /= 1024;
		i++;
	}
	return `${n < 0 ? '-' : ''}${num(x, i > 0 && x < 10 ? 1 : 0)} ${UNITS[i]}`;
}

const STEPS: [Intl.RelativeTimeFormatUnit, number][] = [
	['second', 60],
	['minute', 60],
	['hour', 24],
	['day', 30],
	['month', 12],
	['year', Infinity]
];

/** Relativno vrijeme („prije 40 sekundi“, „40 seconds ago“, „jučer“); neispravan ulaz vraća se nepromijenjen. */
export function ago(iso: string, now: number = Date.now()): string {
	const ms = Date.parse(iso);
	if (Number.isNaN(ms)) return iso;
	let v = (ms - now) / 1000;
	const f = cached('r', { numeric: 'auto' }, (loc) => new Intl.RelativeTimeFormat(loc, { numeric: 'auto' }));
	for (const [unit, size] of STEPS) {
		if (Math.abs(v) < size) return f.format(Math.round(v), unit);
		v /= size;
	}
	return f.format(Math.round(v), 'year');
}

export function short(commit: string | null | undefined): string {
	return commit ? commit.slice(0, 7) : '';
}
