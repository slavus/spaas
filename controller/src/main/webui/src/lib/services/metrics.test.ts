import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { ServiceMetricsView } from '#lib/metrics.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: ServiceMetrics } = await import('./ServiceMetrics.svelte');
const { default: UsageMeter } = await import('./UsageMeter.svelte');
const { default: DiskTree } = await import('./DiskTree.svelte');
const { containerUsage } = await import('./metrics');

const pts = (values: (number | null)[]) => ({ from: 1_700_000_000, step: 240, values });

function view(over: Partial<ServiceMetricsView> = {}): ServiceMetricsView {
	return {
		series: { cpu: pts([10, 20]), mem: pts([1e8, 2e8]) },
		containers: [
			{ container: 'app', name: 'demo-app-1', state: 'running', cpu: 25, mem: 128 * 1024 * 1024, cpuLimit: 0.5, memLimit: 256 * 1024 * 1024 },
			{ container: 'db', name: 'demo-db-1', state: 'running', cpu: 5, mem: 64 * 1024 * 1024, cpuLimit: null, memLimit: null }
		],
		dataBytes: 3 * 1024 ** 3,
		backupBytes: 512 * 1024 ** 2,
		domain: null,
		traffic: null,
		...over
	};
}

function stub(v: ServiceMetricsView) {
	const calls: string[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			calls.push(url);
			return new Response(JSON.stringify(v), { status: 200 });
		})
	);
	return calls;
}

afterEach(() => vi.unstubAllGlobals());

describe('metrike servisa', () => {
	it('serviceChartsHideRequestsWhenNotExposed', async () => {
		const calls = stub(view());
		render(ServiceMetrics, { service: 'demo' });
		expect(await screen.findByText(t('servisMetrike.nijeIzlozen'))).toBeInTheDocument();
		expect(screen.getAllByRole('img')).toHaveLength(2);
		expect(calls[0]).toBe('/api/metrics/services/demo?range=24h');
	});

	it('izloženi servis ima graf zahtjeva i p95 u zaglavlju', async () => {
		stub(view({ domain: 'demo.x.hr', traffic: { rps: 3.2, e5: 0, p95Ms: 140 }, series: { cpu: pts([1]), mem: pts([1]), rps: pts([1, 2]) } }));
		render(ServiceMetrics, { service: 'demo' });
		expect(await screen.findByText(t('servisMetrike.zahtjeviNow', { rps: '3,2', p95: '140 ms' }))).toBeInTheDocument();
		expect(screen.getAllByRole('img')).toHaveLength(3);
		expect(screen.queryByText(t('servisMetrike.nijeIzlozen'))).toBeNull();
	});

	it('containerMeterAgainstLimit: CPU i RAM prema limitu', () => {
		const u = containerUsage(view(), 'app');
		expect(u).toEqual({ cpu: 25, mem: 128 * 1024 * 1024, cpuLimit: 0.5, memLimit: 256 * 1024 * 1024 });
		const { container } = render(UsageMeter, { value: u!.cpu, limit: u!.cpuLimit, kind: 'cpu' });
		const meter = container.querySelector('.meter i') as HTMLElement;
		// 25 % jedne jezgre od limita 0,5 jezgre = 50 %
		expect(meter.style.width).toBe('50%');
		expect(container).toHaveTextContent(t('servisMetrike.odLimita', { v: '25 %', limit: '0,5' }));
		const ram = render(UsageMeter, { value: u!.mem, limit: u!.memLimit, kind: 'mem' });
		expect((ram.container.querySelector('.meter i') as HTMLElement).style.width).toBe('50%');
		expect(ram.container).toHaveTextContent('128 M / 256 M');
	});

	it('containerWithoutLimitShowsValueOnly', () => {
		const u = containerUsage(view(), 'db');
		const { container } = render(UsageMeter, { value: u!.mem, limit: u!.memLimit, kind: 'mem' });
		expect(container.querySelector('.meter')).toBeNull();
		expect(container).toHaveTextContent('64 M');
		expect(containerUsage(view(), 'nema')).toBeNull();
	});

	it('diskTreeShowsSizes', () => {
		render(DiskTree, { paths: ['/services/demo/_data', '/services/demo/.env'], dataBytes: 3 * 1024 ** 3, backupBytes: 512 * 1024 ** 2 });
		const data = screen.getByTestId('size-data');
		expect(data).toHaveTextContent('3 G');
		expect(screen.getByTestId('size-backup')).toHaveTextContent('512 M');
		expect(within(screen.getByRole('list')).getAllByRole('listitem')).toHaveLength(2);
	});
});

describe('metrike servisa (popravci)', () => {
	it('duAgeShownAndStaleWarned: izmjereno prije N min; starije od 2 h narančasto', () => {
		const now = Date.now() / 1000;
		const fresh = render(DiskTree, { paths: [], dataBytes: 1, backupBytes: 1, duTs: now - 20 * 60 });
		expect(screen.getByTestId('du-age')).toHaveTextContent(t('servisMetrike.izmjerenoPrije', { n: 20 }));
		expect(screen.getByTestId('du-age')).not.toHaveClass('stale');
		fresh.unmount();
		render(DiskTree, { paths: [], dataBytes: 1, backupBytes: 1, duTs: now - 3 * 3600 });
		expect(screen.getByTestId('du-age')).toHaveClass('stale');
		expect(screen.getByTestId('du-age')).toHaveTextContent(t('servisMetrike.izmjerenoStaro', { n: 3 }));
	});

	it('cpuHeaderAsPercentOfLimit: zaglavlje CPU-a je u % limita kao i graf', async () => {
		stub(view({ series: { cpu: pts([10, 25]), mem: pts([1]) } }));
		render(ServiceMetrics, { service: 'demo' });
		// app 0,5 + db bez limita: zbroj limita nije poznat, % jedne jezgre
		expect(await screen.findByText(t('servisMetrike.cpuJezgra', { v: '25 %' }))).toBeInTheDocument();
	});

	it('cpuHeader uz limite svih kontejnera', async () => {
		const v = view({ series: { cpu: pts([10, 25]), mem: pts([1]) } });
		v.containers = v.containers.map((c) => ({ ...c, cpuLimit: 0.25 }));
		stub(v);
		render(ServiceMetrics, { service: 'demo' });
		// 25 % jedne jezgre od 0,5 jezgre = 50 % limita
		expect(await screen.findByText(t('servisMetrike.cpuOd', { v: '50 %', limit: '0,5' }))).toBeInTheDocument();
	});
});
