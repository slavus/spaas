import { describe, expect, it } from 'vitest';
import { baseCert, fmtBytes, fmtMs, fmtPct, fmtRate, hot, lastValue, sortedRoutes, type RouteRow } from './metrics';

/** Intl u hr-HR stavlja tvrdi razmak; testovi ga čitaju kao obični. */
const sp = (s: string) => s.replace(/ | /g, ' ');

describe('formatiranje (hr)', () => {
	it('fmtRate: decimalni zarez ispod 10, bez podataka crtica', () => {
		expect(fmtRate(1.234)).toBe('1,2');
		expect(fmtRate(42.6)).toBe('43');
		expect(sp(fmtRate(12345))).toBe('12.345');
		expect(fmtRate(null)).toBe('–');
	});

	it('fmtBytes: binarne jedinice', () => {
		expect(fmtBytes(512)).toBe('512 B');
		expect(fmtBytes(1536 * 1024 * 1024)).toBe('1,5 G');
		expect(fmtBytes(256 * 1024 * 1024)).toBe('256 M');
		expect(fmtBytes(undefined)).toBe('–');
	});

	it('fmtMs i fmtPct', () => {
		expect(fmtMs(120.4)).toBe('120 ms');
		expect(fmtMs(1530)).toBe('1,5 s');
		// postotak kroz Intl (tvrdi razmak u hr, bez razmaka u en)
		expect(sp(fmtPct(0.42))).toBe('0,4 %');
		expect(sp(fmtPct(75.4))).toBe('75 %');
		expect(fmtPct(NaN)).toBe('–');
	});

	it('hot: strogo iznad praga', () => {
		expect(hot(75)).toBe(false);
		expect(hot(75.1)).toBe(true);
		expect(hot(91, 90)).toBe(true);
		expect(hot(null)).toBe(false);
	});

	it('lastValue preskače praznine na kraju', () => {
		expect(lastValue({ from: 0, step: 60, values: [1, 2, null] })).toBe(2);
		expect(lastValue({ from: 0, step: 60, values: [] })).toBeNull();
	});
});

const row = (domain: string, rps: number | null, kind: RouteRow['kind'] = 'service'): RouteRow => ({
	domain,
	kind,
	service: null,
	container: null,
	upstream: null,
	upstreamHealthy: null,
	rps,
	p95Ms: null,
	e5pct: null,
	spark: []
});

describe('promet', () => {
	it('sortedRoutes: po req/s, bez podataka na kraju, _other zadnji', () => {
		const out = sortedRoutes([row('_other', 99, 'other'), row('a', null), row('b', 3), row('c', 10)]);
		expect(out.map((r) => r.domain)).toEqual(['c', 'b', 'a', '_other']);
	});

	it('baseCert: najkraći među domenama bazne domene', () => {
		expect(baseCert({ 'a.x.hr': 40, 'b.x.hr': 12, 'drugo.com': 3 }, 'x.hr')).toEqual({ domain: '*.x.hr', days: 12 });
		expect(baseCert({ 'drugo.com': 3 }, null)).toEqual({ domain: 'drugo.com', days: 3 });
		expect(baseCert({}, 'x.hr')).toBeNull();
	});
});

describe('pragovi i starost mjerenja', () => {
	it('overThreshold: pragovi noda, disk prema pragu upozorenja', async () => {
		const { overThreshold } = await import('./metrics');
		const th = { cpu: 90, mem: 80, disk: 70, diskCritical: 95, cpuWindowMinutes: 5 };
		expect(overThreshold({ cpu: 85, mem: 10, disk: 10 }, th)).toBe(false);
		expect(overThreshold({ cpu: 91, mem: 10, disk: 10 }, th)).toBe(true);
		expect(overThreshold({ cpu: 10, mem: 10, disk: 71 }, th)).toBe(true);
		// bez pragova zadani 75
		expect(overThreshold({ cpu: 76, mem: null, disk: null })).toBe(true);
	});

	it('ageMinutes', async () => {
		const { ageMinutes } = await import('./metrics');
		expect(ageMinutes(1000, 1000 * 1000 + 30 * 60_000)).toBe(30);
		expect(ageMinutes(null)).toBeNull();
	});
});
