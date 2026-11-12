import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

const pts = (values: (number | null)[]) => ({ from: 1_700_000_000, step: 300, values });

function route(domain: string, rps: number | null, e5pct: number | null, service: string | null = 'svc-' + domain) {
	return {
		domain,
		kind: service ? 'service' : 'route',
		service,
		container: service ? 'app' : null,
		upstream: 'app:80',
		upstreamHealthy: null,
		rps,
		p95Ms: 120,
		e5pct,
		spark: [1, 2, 3]
	};
}

function stub(view: unknown) {
	const calls: string[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			calls.push(url);
			return new Response(JSON.stringify(view), { status: 200 });
		})
	);
	return calls;
}

const VIEW = {
	totals: { rps: pts([1, 2, 3]), e5pct: pts([0, 0.5, null]) },
	routes: [
		route('a.x.hr', 2, 0.2),
		route('b.x.hr', 30, 4.5),
		route('c.x.hr', null, null),
		route('ext.example.com', 9, 1, null)
	],
	certDays: { 'a.x.hr': 10, 'b.x.hr': 50 },
	edge: 'edge1'
};

afterEach(() => vi.unstubAllGlobals());

describe('Promet', () => {
	it('rendersRoutesSortedByRps', async () => {
		const calls = stub(VIEW);
		render(Page);
		const rows = await screen.findAllByTestId('route-row');
		expect(rows.map((r) => within(r).getAllByRole('cell')[0].textContent)).toEqual([
			'b.x.hr',
			'ext.example.com',
			'a.x.hr',
			'c.x.hr'
		]);
		expect(calls[0]).toBe('/api/metrics/traffic?range=24h');
	});

	it('fiveXxRedAboveOnePercent', async () => {
		stub(VIEW);
		render(Page);
		const rows = await screen.findAllByTestId('route-row');
		const e5 = rows.map((r) => within(r).getByTestId('e5'));
		expect(e5[0]).toHaveClass('bad'); // 4,5 %
		expect(e5[1]).not.toHaveClass('bad'); // točno 1 %
		expect(e5[2]).not.toHaveClass('bad');
	});

	it('certDaysWarnBelow14', async () => {
		session.status = { head: 'h', repoError: null, driftError: null, cluster: 'c', baseDomain: 'x.hr', nodes: [] };
		stub(VIEW);
		render(Page);
		const days = await screen.findByTestId('cert-days');
		expect(days).toHaveClass('warn');
		expect(days).toHaveTextContent('10');
		session.status = null;
	});

	it('certDays bez upozorenja od 14 dana', async () => {
		session.status = { head: 'h', repoError: null, driftError: null, cluster: 'c', baseDomain: 'x.hr', nodes: [] };
		stub({ ...VIEW, certDays: { 'a.x.hr': 14 } });
		render(Page);
		expect(await screen.findByTestId('cert-days')).not.toHaveClass('warn');
		session.status = null;
	});

	it('denyWithoutNodeView', async () => {
		session.me = { ...session.me!, cluster: ['svc.view'] };
		const calls = stub(VIEW);
		const { container } = render(Page);
		expect(container.querySelector('[data-perm="node.view"]')).not.toBeNull();
		expect(screen.queryByText(t('promet.naslov'))).toBeNull();
		expect(calls).toHaveLength(0);
	});

	it('istekao certifikat: „istekao prije N dana“', async () => {
		session.status = { head: 'h', repoError: null, driftError: null, cluster: 'c', baseDomain: 'x.hr', nodes: [] };
		stub({ ...VIEW, certDays: { 'a.x.hr': -3 } });
		render(Page);
		const days = await screen.findByTestId('cert-days');
		expect(days).toHaveClass('expired');
		expect(days).toHaveTextContent(t('promet.istekao', { n: 3 }));
		session.status = null;
	});
});
