import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

const load = (node: string, cpu: number, mem = 10, disk = 20) => ({ node, cpu, mem, disk, state: 'ok' });

const route = (domain: string, rps: number, e5pct = 0) => ({
	domain,
	kind: 'service',
	service: 'svc-' + domain,
	container: 'app',
	upstream: 'app:80',
	upstreamHealthy: null,
	rps,
	p95Ms: 80,
	e5pct,
	spark: [1, 2, 3]
});

const OVERVIEW = {
	rps: 42.5,
	e5pct: 0.2,
	busiest: [
		load('a', 90),
		load('b', 80),
		load('c', 70),
		load('d', 60),
		load('e', 50),
		load('f', 40)
	],
	top5: [route('a.x.hr', 9), route('b.x.hr', 7, 3), route('c.x.hr', 5), route('d.x.hr', 3), route('e.x.hr', 1)],
	certDays: { 'a.x.hr': 30 },
	nodes: {},
	ts: 1_700_000_000,
	// prag CPU-a noda b je 85: 80 % nije iznad praga
	thresholds: { b: { cpu: 85, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 } }
};

let urls: string[] = [];

beforeEach(() => {
	urls = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			urls.push(url);
			let body: unknown = [];
			if (url === '/api/metrics/overview') body = OVERVIEW;
			else if (url.startsWith('/api/history')) body = { commits: [], running: [] };
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
});

afterEach(() => {
	vi.useRealTimers();
	vi.unstubAllGlobals();
});

describe('Pregled s metrikama', () => {
	it('busiestSixWithMeters: šest nodeova, tri mjerača, narančasto iznad 75', async () => {
		render(Page);
		const panel = (await screen.findByText(t('pregled.najopterecenije'))).closest('fieldset') as HTMLElement;
		const rows = await within(panel).findAllByTestId('busy-row');
		expect(rows).toHaveLength(6);
		expect(rows.map((r) => within(r).getAllByRole('cell')[0].textContent?.trim())).toEqual(['a', 'b', 'c', 'd', 'e', 'f']);
		for (const r of rows) expect(r.querySelectorAll('.meter')).toHaveLength(3);
		expect(rows[0].querySelector('.meter.hot')).not.toBeNull();
		expect(rows[2].querySelector('.meter.hot')).toBeNull();
		expect(rows[1].querySelector('.meter.hot')).toBeNull();
		expect(within(panel).getByRole('link', { name: t('pregled.sviNodeovi') })).toHaveAttribute('href', '/nodes');
	});

	it('topFiveDomains: domene, 5xx crveno iznad 1 %, poveznica na Promet', async () => {
		render(Page);
		const panel = (await screen.findByText(t('pregled.promet'))).closest('fieldset') as HTMLElement;
		const rows = await within(panel).findAllByTestId('top-row');
		expect(rows.map((r) => within(r).getAllByRole('cell')[0].textContent?.trim())).toEqual([
			'a.x.hr',
			'b.x.hr',
			'c.x.hr',
			'd.x.hr',
			'e.x.hr'
		]);
		expect(within(rows[1]).getByTestId('e5')).toHaveClass('bad');
		expect(within(rows[0]).getByTestId('e5')).not.toHaveClass('bad');
		expect(within(panel).getByRole('link', { name: t('pregled.savPromet') })).toHaveAttribute('href', '/traffic');
		// zahtjevi u kutiji Klaster
		expect(screen.getByTestId('klaster-rps')).toHaveTextContent('43');
	});

	it('pollStopsOnDestroy: overview i pažnja svakih 15 s, nakon uništenja ništa', async () => {
		vi.useFakeTimers();
		const { unmount } = render(Page);
		await vi.advanceTimersByTimeAsync(0);
		const count = (u: string) => urls.filter((x) => x === u).length;
		expect(count('/api/metrics/overview')).toBe(1);
		expect(count('/api/attention')).toBe(1);
		await vi.advanceTimersByTimeAsync(15_000);
		expect(count('/api/metrics/overview')).toBe(2);
		expect(count('/api/attention')).toBe(2);
		unmount();
		await vi.advanceTimersByTimeAsync(60_000);
		expect(count('/api/metrics/overview')).toBe(2);
		expect(count('/api/attention')).toBe(2);
	});
});
