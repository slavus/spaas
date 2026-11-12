import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

const state = vi.hoisted(() => ({ tab: 'security' }));
vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({
	page: {
		get url() {
			return new URL(`http://localhost/nodes/n1${state.tab ? `?tab=${state.tab}` : ''}`);
		},
		params: { name: 'n1' }
	}
}));

// popis nodeova mjeri visinu (bind:clientHeight); jsdom nema ResizeObserver
globalThis.ResizeObserver ??= class {
	observe() {}
	unobserve() {}
	disconnect() {}
} as unknown as typeof ResizeObserver;

const { default: Page } = await import('./[name]/+page.svelte');
const { default: ListPage } = await import('./+page.svelte');

const NODE = { name: 'n1', address: '10.0.0.1', origin: 'spaas', mode: 'ssh', labels: [], edge: false, services: [] };

function stub(node: Record<string, unknown> = NODE) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			let body: unknown = {};
			if (url === '/api/nodes') body = [node];
			else if (url === '/api/attention/nodes') body = {};
			else if (url === '/api/attention/handshakes') body = { ages: {} };
			else if (url === '/api/services' || url.startsWith('/api/attention')) body = [];
			else if (url === '/api/nodes/n1/fail2ban') body = { jails: [{ name: 'sshd', banned: ['203.0.113.9'] }] };
			else if (url === '/api/nodes/n1/os-updates') body = { status: { available: 3, packages: [], repos: [] } };
			else if (url === '/api/nodes/n1/profile') body = { profiles: [], status: null };
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

function as(cluster: string[], viewAs: string | null = null) {
	session.me = { ...session.me!, cluster, viewAs };
}

afterEach(() => {
	vi.unstubAllGlobals();
	state.tab = 'security';
});

const button = (key: string) => screen.queryByRole('button', { name: t(key) });

describe('kartice noda prema pravima', () => {
	it('operatorNodeTabs: node.manage bez cluster.settings nema profil ni odblokiranje, ali ima ažuriranje i suhu probu', async () => {
		stub();
		as(['node.view', 'node.manage']);
		state.tab = 'profile';
		const profile = render(Page);
		expect(await screen.findByRole('button', { name: t('profil.suhaProba') })).not.toBeDisabled();
		expect(button('profil.spremi')).toBeNull();
		expect(button('profil.primijeni')).toBeNull();
		expect(screen.getByTestId('profile-form')).toBeDisabled();
		profile.unmount();

		state.tab = 'security';
		const security = render(Page);
		expect(await screen.findByText('203.0.113.9')).toBeInTheDocument();
		expect(button('sigurnost.odbanaj')).toBeNull();
		// osvježavanje je samo čitanje: dostupno svima
		expect(button('sigurnost.osvjezi')).not.toBeDisabled();
		security.unmount();

		state.tab = 'system';
		render(Page);
		expect(await screen.findByRole('button', { name: t('sustav.provjeri') })).not.toBeDisabled();
	});

	it('nodeTabsForViewerAndViewAs: čitač bez akcija; admin u „prikaži kao“ s onemogućenim akcijama', async () => {
		stub();
		as(['node.view']);
		state.tab = 'system';
		const viewer = render(Page);
		await waitFor(() => expect(screen.queryByText(t('node.ucitavam'))).toBeNull());
		expect(button('sustav.provjeri')).toBeNull();
		expect(button('sustav.azuriraj')).toBeNull();
		viewer.unmount();

		as(['node.view', 'node.manage', 'cluster.settings'], 'ana');
		state.tab = 'security';
		const viewAs = render(Page);
		expect(await screen.findByRole('button', { name: t('sigurnost.odbanaj') })).toBeDisabled();
		viewAs.unmount();

		as(['node.view', 'node.manage', 'cluster.settings']);
		render(Page);
		expect(await screen.findByRole('button', { name: t('sigurnost.odbanaj') })).not.toBeDisabled();
	});

	it('osUpdateAndResumeNeedNodeManage: „Ažuriraj OS“ i „nastavi pripremu“ samo uz node.manage, u „prikaži kao“ onemogućeni', async () => {
		stub({ ...NODE, provisioning: 'failed', provisioningStep: 'docker' });
		as(['node.view']);
		const list = render(ListPage);
		await screen.findByText(t('nodeovi.jedNodeova'), { exact: false });
		expect(button('nodeovi.azurirajOs')).toBeNull();
		list.unmount();

		state.tab = '';
		const overview = render(Page);
		await screen.findByText(t('nodeovi.priprema.failed'));
		expect(button('node.nastaviPripremu')).toBeNull();
		overview.unmount();

		as(['node.view', 'node.manage'], 'ana');
		const list2 = render(ListPage);
		expect(await screen.findByRole('button', { name: t('nodeovi.azurirajOs') })).toBeDisabled();
		list2.unmount();
		render(Page);
		expect(await screen.findByRole('button', { name: t('node.nastaviPripremu') })).toBeDisabled();
	});

	it('installAllNodes: „Instaliraj na sve nodeove“ uz node.manage šalje POST i otvara posao; čitač ga nema', async () => {
		stub();
		as(['node.view']);
		const view = render(ListPage);
		await screen.findByText(t('nodeovi.jedNodeova'), { exact: false });
		expect(button('nodeovi.instalirajSve')).toBeNull();
		view.unmount();

		as(['node.view', 'node.manage'], 'ana');
		const viewAs = render(ListPage);
		expect(await screen.findByRole('button', { name: t('nodeovi.instalirajSve') })).toBeDisabled();
		viewAs.unmount();

		as(['node.view', 'node.manage']);
		const posts: string[] = [];
		const base = globalThis.fetch;
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init?: RequestInit) => {
				if (init?.method === 'POST') {
					posts.push(url);
					return new Response(JSON.stringify({ jobId: 'job-all' }), { status: 200 });
				}
				return base(url, init);
			})
		);
		render(ListPage);
		const btn = await screen.findByRole('button', { name: t('nodeovi.instalirajSve') });
		await waitFor(() => expect(btn).not.toBeDisabled());
		await fireEvent.click(btn);
		await waitFor(() => expect(posts).toEqual(['/api/nodes/install-all']));
		const { goto } = await import('$app/navigation');
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/job-all'));
	});
});

describe('pregled noda s metrikama', () => {
	const pts = (values: (number | null)[]) => ({ from: 1_700_000_000, step: 240, values });

	function stubMetrics(metrics: Record<string, unknown>, services: unknown[] = []) {
		const calls: string[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				calls.push(url);
				let body: unknown = {};
				if (url === '/api/nodes') body = [{ ...NODE, hw: { cores: 4, memMb: 8192, diskGb: 80 } }];
				else if (url === '/api/attention/nodes/n1') body = [];
				else if (url === '/api/attention/handshakes') body = { ages: {} };
				else if (url === '/api/services') body = services;
				else if (url.startsWith('/api/metrics/nodes/n1')) body = metrics;
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		return calls;
	}

	const VIEW = {
		now: { node: 'n1', cpu: 82, mem: 50, disk: 40, state: 'ok' },
		series: { cpu: pts([10, 82]), mem: pts([40, 50]), disk: pts([40, 40]), rx: pts([100, 200]), tx: pts([10, 20]) },
		fs: [{ mount: '/', total: 100 * 1024 ** 3, used: 40 * 1024 ** 3, avail: 60 * 1024 ** 3 }],
		memTotal: 8 * 1024 ** 3,
		rxBps: 2048,
		txBps: 1024,
		services: [
			{ service: 'wiki', cpu: 12, mem: 300 * 1024 ** 2, cpuLimit: 1, memLimit: 1024 ** 3, dataBytes: 2 * 1024 ** 3, backupBytes: 700 * 1024 ** 2 }
		]
	};

	it('nodeServicesTableHasData: CPU, RAM, _data i backup po servisu; rack s tri mjerača', async () => {
		state.tab = '';
		as(['node.view']);
		const calls = stubMetrics(VIEW, [
			{ name: 'wiki', node: 'n1', domain: null, state: 'ok', containers: [{ name: 'app', image: 'x', backup: 'files' }] }
		]);
		render(Page);
		const row = (await screen.findByText('wiki')).closest('tr') as HTMLElement;
		await waitFor(() => expect(row.querySelector('[data-testid="svc-data"]')).toHaveTextContent('2 G'));
		expect(row.querySelector('[data-testid="svc-backup"]')).toHaveTextContent('700 M');
		expect(row.querySelectorAll('.meter')).toHaveLength(2);
		const rack = screen.getByTestId('rack');
		expect(rack.querySelectorAll('.meter')).toHaveLength(3);
		// CPU iznad 75 %: narančasti mjerač
		expect(rack.querySelector('[data-testid="rack-cpu"] .meter.hot')).not.toBeNull();
		expect(screen.getByText(t('node.mreza'))).toBeInTheDocument();
		expect(screen.getAllByRole('img', { name: /CPU, zadnja 24 h|RAM, zadnja 24 h/ })).toHaveLength(2);
		expect(calls).toContain('/api/metrics/nodes/n1?range=24h');
	});

	it('nodeOverviewNoCollectorNote: napomena i gumb ponovne instalacije uz node.manage (POST, pa posao)', async () => {
		state.tab = '';
		as(['node.view', 'node.manage']);
		const calls = stubMetrics({ ...VIEW, now: { node: 'n1', cpu: null, mem: null, disk: null, state: 'no-collector' }, services: [] });
		const posts: string[] = [];
		const base = globalThis.fetch;
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init?: RequestInit) => {
				if (init?.method === 'POST') {
					posts.push(url);
					return new Response(JSON.stringify({ jobId: 'job-9' }), { status: 200 });
				}
				return base(url, init);
			})
		);
		render(Page);
		expect(await screen.findByText(t('node.bezKolektora'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('node.ponoviInstalaciju') }));
		await waitFor(() => expect(posts).toEqual(['/api/nodes/n1/install']));
		const { goto } = await import('$app/navigation');
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/job-9'));
		expect(calls.length).toBeGreaterThan(0);
	});

	it('bez node.manage ili u „prikaži kao“ gumba nema ili je onemogućen', async () => {
		state.tab = '';
		as(['node.view']);
		stubMetrics({ ...VIEW, now: { node: 'n1', cpu: null, mem: null, disk: null, state: 'no-collector' }, services: [] });
		const view = render(Page);
		expect(await screen.findByText(t('node.bezKolektora'))).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('node.ponoviInstalaciju') })).toBeNull();
		view.unmount();
		as(['node.view', 'node.manage'], 'ana');
		render(Page);
		expect(await screen.findByRole('button', { name: t('node.ponoviInstalaciju') })).toBeDisabled();
	});

	it('pragovi noda: CPU 82 % ispod praga 90 nije narančast', async () => {
		state.tab = '';
		as(['node.view']);
		stubMetrics({ ...VIEW, thresholds: { cpu: 90, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 } });
		render(Page);
		const rack = await screen.findByTestId('rack');
		await waitFor(() => expect(rack.querySelector('[data-testid="rack-cpu"] .meter')).not.toBeNull());
		expect(rack.querySelector('[data-testid="rack-cpu"] .meter.hot')).toBeNull();
	});

	it('_data s mjerenjem starijim od 2 h je označen', async () => {
		state.tab = '';
		as(['node.view']);
		const old = Math.round(Date.now() / 1000) - 3 * 3600;
		stubMetrics({ ...VIEW, services: [{ ...VIEW.services[0], duTs: old }] }, [
			{ name: 'wiki', node: 'n1', domain: null, state: 'ok', containers: [{ name: 'app', image: 'x', backup: 'files' }] }
		]);
		render(Page);
		const row = (await screen.findByText('wiki')).closest('tr') as HTMLElement;
		await waitFor(() => expect(row.querySelector('[data-testid="svc-data"]')).toHaveClass('du-stale'));
		expect(row.querySelector('[data-testid="svc-data"]')).toHaveAttribute('title', t('node.duKasni', { n: 3 }));
	});
});
