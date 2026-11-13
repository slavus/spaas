import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { NODE_MODES } from '#lib/api.ts';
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

describe('način rada noda', () => {
	const EDGE = { name: 'e1', address: '203.0.113.1', origin: 'spaas', mode: 'ssh', labels: [], edge: true, services: [], wgIp: '10.10.0.1' };
	const N1 = { ...NODE, wgIp: '10.10.0.5' };

	/** GET po URL-u, PUT načina zapisuje tijelo i vraća `mode` odgovor. */
	function stubMode(
		nodes: Record<string, unknown>[] | (() => Record<string, unknown>[]),
		mode: Record<string, unknown> = { commit: 'c2', jobId: 'job-m', warnings: [] },
		onPut?: () => void
	) {
		const puts: { url: string; body: unknown }[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init?: RequestInit) => {
				if (init?.method === 'PUT') {
					puts.push({ url, body: JSON.parse(String(init.body)) });
					onPut?.();
					return new Response(JSON.stringify(mode), { status: 200 });
				}
				let body: unknown = {};
				if (url === '/api/nodes') body = typeof nodes === 'function' ? nodes() : nodes;
				else if (url === '/api/status') body = { head: 'h1', nodes: [] };
				else if (url === '/api/attention/nodes') body = {};
				else if (url === '/api/attention/handshakes') body = { ages: {} };
				else if (url === '/api/services' || url.startsWith('/api/attention')) body = [];
				else if (url === '/api/nodes/n1/os-updates' || url === '/api/nodes/e1/os-updates') body = { status: null };
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		return puts;
	}

	it('modeSwitchConfirmShowsWarnings: potvrda objašnjava promjenu, PUT s HEAD-om, upozorenja uz poveznicu na posao', async () => {
		state.tab = 'system';
		as(['node.view', 'node.manage']);
		session.status = null;
		const puts = stubMode([N1, EDGE], {
			commit: 'c2',
			jobId: 'job-m',
			warnings: [{ code: 'AGENT_PORT_PUBLIC', message: 'port agenta 7080 je dostupan izvana' }]
		});
		render(Page);
		expect(await screen.findByText(t('nacinRada.opisSsh'))).toBeInTheDocument();
		await fireEvent.click(await screen.findByRole('button', { name: t('nacinRada.ukljuci') }));
		const dialog = screen.getByRole('alertdialog');
		expect(dialog).toHaveTextContent(t('nacinRada.potvrdaAgent', { node: 'n1' }));
		expect(puts).toHaveLength(0);
		await fireEvent.click(screen.getByRole('button', { name: t('nacinRada.potvrdi') }));
		await waitFor(() => expect(puts).toEqual([{ url: '/api/nodes/n1/mode', body: { mode: 'agent', expectedHead: 'h1' } }]));
		expect(await screen.findByText('port agenta 7080 je dostupan izvana', { exact: false })).toBeInTheDocument();
		expect(screen.getByRole('link', { name: t('posao.otvori') })).toHaveAttribute('href', '/jobs/job-m');
		const { goto } = await import('$app/navigation');
		expect(goto).not.toHaveBeenCalledWith('/jobs/job-m');
	});

	it('modeSwitchWithWarningsReloadsNode: nakon upozorenja čip i gumb pokazuju novi način', async () => {
		state.tab = 'system';
		as(['node.view', 'node.manage']);
		session.status = null;
		let current = 'ssh';
		stubMode(
			() => [{ ...N1, mode: current }, EDGE],
			{ commit: 'c2', jobId: 'job-m', warnings: [{ code: 'AGENT_PORT_PUBLIC', message: 'port agenta' }] },
			() => (current = 'agent')
		);
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('nacinRada.ukljuci') }));
		await fireEvent.click(screen.getByRole('button', { name: t('nacinRada.potvrdi') }));
		expect(await screen.findByText('port agenta', { exact: false })).toBeInTheDocument();
		expect(await screen.findByRole('button', { name: t('nacinRada.iskljuci') })).toBeInTheDocument();
		expect(screen.getByText(t('nacinRada.opisAgent'))).toBeInTheDocument();
		// upozorenja ostaju nakon ponovnog učitavanja
		expect(screen.getByText('port agenta', { exact: false })).toBeInTheDocument();
	});

	it('povratak na SSH bez upozorenja vodi ravno na posao', async () => {
		state.tab = 'system';
		as(['node.view', 'node.manage']);
		const puts = stubMode([{ ...N1, mode: 'agent' }, EDGE]);
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('nacinRada.iskljuci') }));
		expect(screen.getByRole('alertdialog')).toHaveTextContent(t('nacinRada.potvrdaSsh', { node: 'n1' }));
		await fireEvent.click(screen.getByRole('button', { name: t('nacinRada.potvrdi') }));
		await waitFor(() => expect(puts.map((p) => p.body)).toEqual([{ mode: 'ssh', expectedHead: 'h1' }]));
		const { goto } = await import('$app/navigation');
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/job-m'));
	});

	it('edgeHasNoAgentSwitch: edge ostaje na SSH-u bez prekidača; node bez wg IP-a ima onemogućen prekidač', async () => {
		state.tab = 'system';
		as(['node.view', 'node.manage']);
		stubMode([N1, EDGE]);
		(await import('$app/state')).page.params.name = 'e1';
		try {
			const edge = render(Page);
			expect(await screen.findByText(t('nacinRada.edge'))).toBeInTheDocument();
			expect(button('nacinRada.ukljuci')).toBeNull();
			edge.unmount();
		} finally {
			(await import('$app/state')).page.params.name = 'n1';
		}
		stubMode([NODE, EDGE]);
		render(Page);
		expect(await screen.findByRole('button', { name: t('nacinRada.ukljuci') })).toBeDisabled();
		expect(screen.getByText(t('nacinRada.bezWg'))).toBeInTheDocument();
	});

	it('viewAsDisablesSwitch: čitač bez prekidača, „prikaži kao“ s onemogućenim', async () => {
		state.tab = 'system';
		as(['node.view']);
		stubMode([N1, EDGE]);
		const viewer = render(Page);
		expect(await screen.findByText(t('nacinRada.opisSsh'))).toBeInTheDocument();
		expect(button('nacinRada.ukljuci')).toBeNull();
		viewer.unmount();
		as(['node.view', 'node.manage'], 'ana');
		render(Page);
		expect(await screen.findByRole('button', { name: t('nacinRada.ukljuci') })).toBeDisabled();
	});

	it('nodesFilterByMode: stupac i filter načina u popisu nodeova', async () => {
		as(['node.view']);
		stubMode([{ ...N1, mode: 'agent', agentLastPush: new Date().toISOString() }, EDGE]);
		render(ListPage);
		await screen.findByText('e1');
		expect(screen.getByRole('columnheader', { name: t('nacinRada.stupac') })).toBeInTheDocument();
		await fireEvent.change(screen.getByRole('combobox', { name: t('nacinRada.filter') }), { target: { value: 'agent' } });
		await waitFor(() => expect(screen.queryByText('e1')).toBeNull());
		expect(screen.getByText('n1')).toBeInTheDocument();
		const row = screen.getByText('n1').closest('tr') as HTMLElement;
		expect(row.querySelector('[data-testid="mode-led"]')).toHaveClass('ok');
	});

	it('nodesModeFilterOptionsFromNodeModes: opcije filtra su svi načini rada', async () => {
		as(['node.view']);
		stubMode([N1, EDGE]);
		render(ListPage);
		await screen.findByText('e1');
		const select = screen.getByRole('combobox', { name: t('nacinRada.filter') }) as HTMLSelectElement;
		expect([...select.options].map((o) => o.value)).toEqual(['', ...NODE_MODES]);
		expect([...select.options].slice(1).map((o) => o.textContent)).toEqual(NODE_MODES.map((m) => t(`nacinRada.${m}`)));
	});

	it('listModeLedRefreshesInPoll: LED načina u popisu prati zadnji push agenta u osvježavanju', async () => {
		vi.useFakeTimers({ shouldAdvanceTime: true });
		try {
			as(['node.view']);
			let push: string | null = new Date().toISOString();
			stubMode(() => [{ ...N1, mode: 'agent', agentLastPush: push }, EDGE]);
			render(ListPage);
			const led = () => (screen.getByText('n1').closest('tr') as HTMLElement).querySelector('[data-testid="mode-led"]');
			await screen.findByText('n1');
			await waitFor(() => expect(led()).toHaveClass('ok'));
			// agent je prestao slati: sljedeće osvježavanje popisa (15 s) to pokazuje
			push = new Date(Date.now() - 10 * 60_000).toISOString();
			await vi.advanceTimersByTimeAsync(15_100);
			await waitFor(() => expect(led()).toHaveClass('warn'));
		} finally {
			vi.useRealTimers();
		}
	});

	it('chassisModeLed: LED načina na kućištu prema zadnjem pushu agenta', async () => {
		state.tab = '';
		as(['node.view']);
		stubMode([{ ...N1, mode: 'agent', agentLastPush: new Date(Date.now() - 5000).toISOString() }, EDGE]);
		const fresh = render(Page);
		const rack = await screen.findByTestId('rack');
		await waitFor(() => expect(rack.querySelector('[data-testid="mode-led"]')).toHaveClass('ok'));
		fresh.unmount();
		stubMode([{ ...N1, mode: 'agent', agentLastPush: null }, EDGE]);
		const never = render(Page);
		await waitFor(() => expect(screen.getByTestId('rack').querySelector('[data-testid="mode-led"]')).toHaveClass('warn'));
		never.unmount();
		stubMode([N1, EDGE]);
		render(Page);
		await waitFor(() => expect(screen.getByTestId('rack').querySelector('[data-testid="mode-led"]')).toHaveClass('off'));
	});
});
