import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { ExternalCaddyCheck } from '#lib/api.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/caddy'), params: {} } }));

const { default: ExternalCaddy } = await import('./ExternalCaddy.svelte');
const { default: CaddyPage } = await import('../../routes/settings/caddy/+page.svelte');
const { default: RoutesPage } = await import('../../routes/routes/+page.svelte');
const { default: NodeDiscovery } = await import('../nodes/NodeDiscovery.svelte');
const { session } = await import('#lib/session.svelte.ts');

const IDS = ['running', 'conf-directory', 'network', 'admin', 'import-sites'];
const SNIPPETS: Record<string, string> = {
	'conf-directory': '- ./conf:/etc/caddy',
	network: 'networks:\n  spaas-network:\n    external: true',
	'import-sites': 'import spaas/sites.caddy'
};

function check(failed: string[] = [], blockers: ExternalCaddyCheck['blockers'] = []): ExternalCaddyCheck {
	return {
		conditions: IDS.map((id) => ({ id, ok: !failed.includes(id), snippet: SNIPPETS[id] ?? null })),
		blockers,
		ready: failed.length === 0 && blockers.length === 0
	};
}

type Call = { method: string; url: string; body: unknown };
const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(routes: Record<string, unknown | (() => unknown)>): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			const r = routes[`${method} ${url}`];
			return json(typeof r === 'function' ? r() : (r ?? {}));
		})
	);
	return calls;
}

const VIEW = { enabled: true, container: 'moj-caddy', sites: 'app.example.hr {\n}\n', global: '# spaas\n' };
const setup = () => render(ExternalCaddy, { container: 'moj-caddy', mode: 'setup' });
const on = () => screen.getByRole('button', { name: t('caddy.vlastitiUkljuci') }) as HTMLButtonElement;

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockClear();
	session.me = null;
	session.status = null;
});

describe('external Caddy', () => {
	it('turnOnIsDisabledUntilReady', async () => {
		let state = check(['import-sites']);
		const calls = stub({
			'POST /api/caddy/external/check': () => state,
			'POST /api/caddy/external/enable': { jobId: 'j1' }
		});
		setup();
		await screen.findByText(t('caddy.uvjet.import-sites'));
		expect(on().disabled).toBe(true);
		expect(screen.getByText(t('caddy.vlastitiUpozorenje'))).toBeTruthy();

		state = check();
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.vlastitiProvjeri') }));
		await waitFor(() => expect(on().disabled).toBe(false));
		await fireEvent.click(on());
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j1'));
		expect(calls.at(-1)?.body).toEqual({ container: 'moj-caddy' });
	});

	it('changing the container needs a new check', async () => {
		stub({ 'POST /api/caddy/external/check': check() });
		setup();
		await waitFor(() => expect(on().disabled).toBe(false));
		await fireEvent.input(screen.getByLabelText(t('caddy.vlastitiKontejner')), { target: { value: 'drugi' } });
		expect(on().disabled).toBe(true);
	});

	it('failedConditionShowsSnippet', async () => {
		stub({ 'POST /api/caddy/external/check': check(['network', 'import-sites']) });
		const { container } = setup();
		await screen.findByText(t('caddy.uvjet.network'));
		const text = container.textContent ?? '';
		expect(text).toContain('spaas-network:');
		expect(text).toContain('import spaas/sites.caddy');
		expect(text).toContain('import spaas/global.caddy');
		// ispunjen uvjet ne traži ništa
		expect(text).not.toContain('./conf:/etc/caddy');
	});

	it('blockersAreListed', async () => {
		stub({
			'POST /api/caddy/external/check': check([], [
				{ code: 'L4_ROUTES', subject: 'ldap' },
				{ code: 'MANUAL_PART', subject: null }
			])
		});
		setup();
		expect(await screen.findByText(t('greska.kod.L4_ROUTES'), { exact: false })).toBeTruthy();
		expect(screen.getByText('ldap')).toBeTruthy();
		expect(screen.getByText(t('greska.kod.MANUAL_PART'), { exact: false })).toBeTruthy();
		expect(on().disabled).toBe(true);
	});

	it('manualPartHiddenInExternalMode', async () => {
		const calls = stub({
			'GET /api/caddy/external': VIEW,
			'POST /api/caddy/external/check': check(),
			'POST /api/caddy/external/disable': { jobId: 'j2' },
			'GET /api/drift': []
		});
		const { container } = render(CaddyPage);
		await screen.findByText(t('caddy.vlastitiSkriveno'));
		await waitFor(() => expect(container.textContent).toContain('app.example.hr {'));
		expect(screen.queryByText(t('caddy.naslov'))).toBeNull();
		expect(screen.queryByRole('button', { name: t('caddy.urediCijeli') })).toBeNull();
		expect(calls.some((c) => c.url === '/api/caddy/manual')).toBe(false);

		await fireEvent.click(screen.getByRole('button', { name: t('caddy.vlastitiIskljuci') }));
		expect(calls.some((c) => c.url.endsWith('/disable'))).toBe(false);
		await fireEvent.click(screen.getAllByRole('button', { name: t('caddy.vlastitiIskljuci') }).at(-1)!);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j2'));
	});

	it('viewAsDoesNotRunTheCheck', async () => {
		session.me = { username: 'ana', viewAs: 'marko', permissions: [], cluster: ['cluster.settings'] } as never;
		const calls = stub({ 'GET /api/caddy/external': VIEW, 'GET /api/drift': [] });
		render(CaddyPage);
		await screen.findByText(t('caddy.vlastitiSkriveno'));
		expect(calls.some((c) => c.method === 'POST')).toBe(false);
	});

	/** Otkrivanje na gatewayu s Caddyjem `caddy:2` (prepoznat) ili bez ijednog prepoznatog proxyja. */
	function discovery(enabled: boolean, proxies: string[], cluster = ['node.manage', 'cluster.settings']) {
		session.me = { username: 'ana', permissions: cluster, cluster } as never;
		session.status = { gatewayNode: 'edge', edgeNode: 'edge' } as never;
		const calls = stub({
			'GET /api/nodes/edge/discovery': {
				os: 'Debian',
				dockerVersion: '29',
				projects: [],
				standalone: [],
				volumes: [],
				proxies: proxies.map((container) => ({
					container,
					project: null,
					image: 'caddy:2',
					configHostPath: '/srv/conf',
					networks: []
				})),
				sshd: {},
				authorizedKeys: 1,
				diskFreeBytes: -1,
				firewall: 'none',
				risks: [],
				warnings: []
			},
			'GET /api/caddy/external': { ...VIEW, enabled },
			'POST /api/caddy/external/check': check()
		});
		render(NodeDiscovery, { node: 'edge' });
		return calls;
	}
	const button = (key: string) => screen.queryAllByRole('button', { name: t(key) });

	it('discoveryOffersKeepingCaddy', async () => {
		discovery(false, ['moj-caddy']);
		await waitFor(() => expect(button('caddy.vlastitiZadrzi')).toHaveLength(1));
		await fireEvent.click(button('caddy.vlastitiZadrzi')[0]);
		expect(((await screen.findByLabelText(t('caddy.vlastitiKontejner'))) as HTMLInputElement).value).toBe('moj-caddy');
	});

	it('keptCaddyWithCustomImageCanBeTakenOver', async () => {
		discovery(true, []);
		await waitFor(() => expect(button('otkrivanje.preuzmiCaddy')).toHaveLength(1));
		expect(button('caddy.vlastitiZadrzi')).toHaveLength(0);
		expect(button('caddy.vlastitiDrugi')).toHaveLength(0);
	});

	it('keepingCaddyNeedsClusterSettings', async () => {
		const calls = discovery(false, ['moj-caddy'], ['node.manage']);
		await waitFor(() => expect(button('otkrivanje.preuzmiCaddy')).toHaveLength(1));
		expect(button('caddy.vlastitiZadrzi')).toHaveLength(0);
		expect(button('caddy.vlastitiDrugi')).toHaveLength(0);
		expect(calls.some((c) => c.url === '/api/caddy/external')).toBe(false);
	});

	it('upgradeHiddenInExternalMode', async () => {
		session.me = { username: 'ana', permissions: ['cluster.settings'], cluster: ['cluster.settings'] } as never;
		const overview = {
			head: null,
			baseDomain: 'example.hr',
			edgeNode: 'edge',
			routes: [],
			peers: [],
			handshakeError: null,
			l4: [],
			caddyImage: { current: 'moj/caddy:1', wanted: 'spaas/caddy:1', upToDate: false, l4: false }
		};
		stub({ 'GET /api/routes': { ...overview, externalCaddy: true } });
		render(RoutesPage);
		await screen.findByText(t('caddy.vlastitiL4'));
		expect(screen.queryByTestId('caddy-outdated')).toBeNull();
		expect(screen.queryByRole('button', { name: t('l4.nadogradi') })).toBeNull();
		expect(screen.queryByRole('button', { name: t('l4.nova') })).toBeNull();
	});
});
