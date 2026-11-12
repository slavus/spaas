import type { Points, Range } from '../metrics';
import { t } from '../i18n/t';

/**
 * Gornja granica osi: najveća vrijednost s 15 % prostora, zaokružena na 1, 2, 2,5 ili 5 × 10^n; najmanje `floor`.
 * Praznine (null) i NaN se ne gledaju.
 */
export function niceMax(values: (number | null | undefined)[], floor = 1): number {
	let m = 0;
	for (const v of values) {
		if (v != null && Number.isFinite(v) && v > m) m = v;
	}
	const target = Math.max(m * 1.15, floor);
	const exp = Math.floor(Math.log10(target));
	const base = 10 ** exp;
	for (const k of [1, 2, 2.5, 5, 10]) {
		if (k * base >= target - 1e-9) return k * base;
	}
	return 10 * base;
}

/**
 * Polilinije (točke „x,y“) za seriju u pravokutniku `w` × `h`; null prekida liniju, pa je svaki neprekinuti dio
 * zaseban niz. Vrijednosti iznad `max` crtaju se na vrhu. Osamljena točka daje kratku vodoravnu crtu.
 */
export function segments(points: Points, w: number, h: number, max: number): string[] {
	const n = points.values.length;
	const out: string[] = [];
	let cur: string[] = [];
	const xs = (i: number) => (n > 1 ? (i / (n - 1)) * w : w / 2);
	const ys = (v: number) => h - (Math.max(0, Math.min(v, max)) / (max > 0 ? max : 1)) * h;
	const flush = () => {
		if (cur.length === 1) {
			const [x, y] = cur[0].split(',').map(Number);
			cur = [`${(x - 1).toFixed(1)},${y.toFixed(1)}`, `${(x + 1).toFixed(1)},${y.toFixed(1)}`];
		}
		if (cur.length > 0) out.push(cur.join(' '));
		cur = [];
	};
	points.values.forEach((v, i) => {
		if (v == null || !Number.isFinite(v)) {
			flush();
			return;
		}
		cur.push(`${xs(i).toFixed(1)},${ys(v).toFixed(1)}`);
	});
	flush();
	return out;
}

const RANGE_SECONDS: Record<Range, number> = {
	'1h': 3600,
	'24h': 86400,
	'7d': 7 * 86400,
	'30d': 30 * 86400,
	'90d': 90 * 86400
};

export function rangeSeconds(range: Range): number {
	return RANGE_SECONDS[range];
}

const unitFmt = (unit: 'minute' | 'hour' | 'day') =>
	new Intl.NumberFormat('hr-HR', {
		style: 'unit',
		unit,
		unitDisplay: unit === 'minute' ? 'short' : 'narrow',
		maximumFractionDigits: 1
	});

const dayMonth = new Intl.DateTimeFormat('hr-HR', { day: 'numeric', month: 'numeric' });

/**
 * Oznake ispod osi x (početak, sredina, sada): za 1 h u minutama, za 24 h u satima („-24 h“, „-12 h“, „sada“), za
 * dulje raspone početak u danima, a sredina je datum (`now` u sekundama).
 */
export function timeLabels(range: Range, now: number): string[] {
	const s = RANGE_SECONDS[range];
	const sada = t('graf.sada');
	if (range === '1h') {
		const f = unitFmt('minute');
		return [f.format(-s / 60), f.format(-s / 120), sada];
	}
	if (range === '24h') {
		const f = unitFmt('hour');
		return [f.format(-s / 3600), f.format(-s / 7200), sada];
	}
	const f = unitFmt('day');
	return [f.format(-s / 86400), dayMonth.format(new Date((now - s / 2) * 1000)), sada];
}

const clock = new Intl.DateTimeFormat('hr-HR', { hour: '2-digit', minute: '2-digit' });
const dayClock = new Intl.DateTimeFormat('hr-HR', {
	day: 'numeric',
	month: 'numeric',
	hour: '2-digit',
	minute: '2-digit'
});

/** Vrijeme točke za očitanje (`ts` u sekundama): za raspon do 12 h samo sat, za dulji i datum. */
export function pointTime(ts: number, spanSeconds: number): string {
	const d = new Date(ts * 1000);
	return spanSeconds > 12 * 3600 ? dayClock.format(d) : clock.format(d);
}
