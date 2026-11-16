import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/svelte';
import type { Drift, NodeSummary, ServiceSummary } from '#lib/api.ts';
import type { AttentionItem } from '#lib/metrics.ts';
import { t, tn } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { fromServer, clusterSummary } = await import('./home');
const { default: Page } = await import('../routes/+page.svelte');

function node(name: string, over: Partial<NodeSummary> = {}): NodeSummary {
	return { name, address: `198.51.100.${name.length}`, edge: false, basePath: '/services', services: [], ...over };
}

function svc(name: string, over: Partial<ServiceSummary> = {}): ServiceSummary {
	return { name, node: 'n1', domain: null, state: 'ok', containers: [], ...over };
}

function item(over: Partial<AttentionItem> & Pick<AttentionItem, 'source' | 'kind'>): AttentionItem {
	return {
		key: `${over.source}:${over.kind}:${over.subject ?? ''}`,
		severity: 'warn',
		subject: '',
		node: null,
		driftKind: null,
		ref: null,
		message: 'poruka',
		since: '2026-11-11T10:00:00Z',
		...over
	};
}

function stubApi(data: {
	nodes: NodeSummary[];
	services: ServiceSummary[];
	drifts?: Drift[];
	attention?: AttentionItem[];
}) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			let body: unknown = {};
			if (url === '/api/nodes') body = data.nodes;
			else if (url === '/api/services') body = data.services;
			else if (url === '/api/drift') body = data.drifts ?? [];
			else if (url.startsWith('/api/history')) body = { commits: [], running: [] };
			else if (url === '/api/attention') body = data.attention ?? [];
			else if (url === '/api/metrics/overview')
				body = { rps: null, e5pct: null, busiest: [], top5: [], certDays: {}, nodes: {}, ts: 0 };
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

afterEach(() => {
	vi.unstubAllGlobals();
	session.status = null;
});

describe('Pregled klastera', () => {
	it('clusterPanelSumsRam', () => {
		const ns = [
			node('edge', { edge: true, memTotalMb: 4096, memAvailableMb: 1024 }),
			node('n1', { memTotalMb: 16384, memAvailableMb: 8192 }),
			// nedostupan node: ne ulazi ni u iskorišteno ni u ukupno
			node('n2', { memTotalMb: null, memAvailableMb: null })
		];
		const s = clusterSummary(ns, [svc('a', { containers: [{ name: 'a', image: 'x', backup: 'none' }] }), svc('b')], 2);
		expect(s).toMatchObject({ nodes: 3, services: 2, containers: 1, attention: 2 });
		expect(s.ramTotalMb).toBe(4096 + 16384);
		expect(s.ramUsedMb).toBe(3072 + 8192);
		expect(s.ramNodes).toBe(2);
	});

	it('clusterPanelSumsRam: panel na stranici prikazuje zbroj', async () => {
		stubApi({
			nodes: [
				node('edge', { edge: true, memTotalMb: 4096, memAvailableMb: 1024 }),
				node('n1', { memTotalMb: 16384, memAvailableMb: 8192 })
			],
			services: [svc('a')]
		});
		render(Page);
		await waitFor(() =>
			expect(screen.getByTestId('klaster-ram').textContent).toContain(
				t('pregled.klasterRamVrijednost', { used: '11', total: '20' })
			)
		);
	});

	it('homeShowsBackupAttention', async () => {
		stubApi({
			nodes: [node('n1')],
			services: [svc('wiki'), svc('ok-servis')],
			attention: [
				item({ source: 'service', kind: 'backup-failed', subject: 'wiki', severity: 'error', message: 'backup nije uspio: disk pun' }),
				item({ source: 'node', kind: 'wg-handshake', subject: 'n1', node: 'n1', message: 'WireGuard handshake star 5 min' })
			]
		});
		render(Page);
		const backup = await screen.findByText(/backup nije uspio: disk pun/);
		expect(backup.closest('.att')?.querySelector('a')?.getAttribute('href')).toBe('/services/wiki?tab=backup');
		const nodeItem = await screen.findByText(/WireGuard handshake star 5 min/);
		expect(nodeItem.closest('.att')?.querySelector('a')?.getAttribute('href')).toBe('/nodes/n1');
		// prazno stanje se ne prikazuje kad ima stavki
		expect(screen.queryByText(t('pregled.paziPrazno'))).toBeNull();
	});

	it('attentionFromServerKeepsHrefs: drift, backup, nadogradnja i node vode na iste putanje', () => {
		const items = fromServer([
			item({ source: 'drift', kind: 'drift', subject: 'd', node: 'n1', driftKind: 'service' }),
			item({ source: 'drift', kind: 'drift', subject: 'edge', node: 'edge', driftKind: 'caddy' }),
			item({ source: 'drift', kind: 'drift', subject: 'n1', node: 'n1', driftKind: 'node' }),
			item({ source: 'apply', kind: 'apply-failed', subject: 'f', severity: 'error' }),
			item({ source: 'service', kind: 'backup-late', subject: 'w', message: 'a' }),
			item({ source: 'service', kind: 'upgrade-failed', subject: 'w', severity: 'error', message: 'b' }),
			item({ source: 'service', kind: 'move-interrupted', subject: 'w', message: 'c' }),
			item({ source: 'service', kind: 'kept-dir', subject: 'w', message: 'd' }),
			item({ source: 'node', kind: 'node-disk', subject: 'n1', node: 'n1', severity: 'error', message: 'm' }),
			item({ source: 'cluster', kind: 'notify-failed', message: 'webhook ne radi' }),
			item({ source: 'cluster', kind: 'ldap-sync-failed', message: 'ldap' }),
			item({ source: 'cluster', kind: 'controller-backup-failed', severity: 'error', message: 'kb' }),
			item({ source: 'upgrade', kind: 'upgrade-available', severity: 'info', message: '2 servisa imaju noviju verziju' })
		]);
		expect(items.map((i) => `${i.kind}:${i.href}`)).toEqual([
			'drift:/history?drift=service/d',
			'drift:/history?drift=caddy/edge',
			'drift:/history?drift=node/n1',
			'failed:/services/f',
			// vrsta pažnje vodi na karticu na kojoj se rješava
			'service:/services/w?tab=backup',
			'service:/services/w?tab=nadogradnja',
			'service:/services/w?tab=postavke',
			// stari direktorij se razrješava na kartici Nadogradnja (provjera na nodeu)
			'service:/services/w?tab=nadogradnja',
			'node:/nodes/n1',
			'cluster:/settings/monitoring',
			'cluster:/settings/ldap',
			'cluster:/settings/backup',
			'upgrade:/services?filter=upgrade'
		]);
		expect(items.filter((i) => i.kind === 'drift').map((i) => `${i.driftKind}:${i.subject}:${i.node}`)).toEqual([
			'service:d:n1',
			'caddy:edge:edge',
			'node:n1:n1'
		]);
		// tekst drifta i neuspjele primjene je prijevod po vrsti; ostalo poruka poslužitelja
		expect(items[0].text).toBeNull();
		expect(items[3].text).toBeNull();
		expect(items[4].text).toBe('a');
		expect(items.at(-1)).toMatchObject({ severity: 'info', text: '2 servisa imaju noviju verziju' });
	});

	it('nadogradnja ima zelenu LED na Pregledu', async () => {
		stubApi({
			nodes: [node('n1')],
			services: [svc('a')],
			attention: [item({ source: 'upgrade', kind: 'upgrade-available', severity: 'info', message: '2 servisa imaju noviju verziju' })]
		});
		render(Page);
		const line = await screen.findByText('2 servisa imaju noviju verziju');
		const att = line.closest('.att') as HTMLElement;
		expect(att.querySelector('.led.ok')).not.toBeNull();
		expect(att.querySelector('a')?.getAttribute('href')).toBe('/services?filter=upgrade');
	});

	it('homeShowsMyServicesWithoutNodeView', async () => {
		const urls: string[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				urls.push(url);
				let body: unknown = {};
				if (url === '/api/services')
					body = [
						svc('nextcloud', { domain: 'oblak.example.hr', containers: [{ name: 'app', image: 'x', backup: 'files' }] }),
						svc('wiki', { state: 'drift' })
					];
				else if (url === '/api/backups')
					body = [{ service: 'nextcloud', node: 'n1', lastStatus: 'ok', lastTs: '2026-11-11T03:00:00Z', lastOkTs: '2026-11-11T03:00:00Z', snapshots: 3, offsite: true, attention: [], backup: null, verify: false, issues: [] }];
				else if (url === '/api/drift') body = [];
				else if (url.startsWith('/api/history')) body = { commits: [], running: [] };
				else if (url === '/api/attention')
					body = [item({ source: 'service', kind: 'backup-late', subject: 'wiki', message: 'backup kasni' })];
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		session.me = {
			username: 'ana',
			displayName: null,
			source: 'ldap',
			mfa: false,
			viewAs: null,
			cluster: [],
			services: { nextcloud: ['svc.view'], wiki: ['svc.view'] },
			anyService: ['svc.view'],
			rbacInvalid: null
		};
		render(Page);

		expect(await screen.findByRole('heading', { name: t('mojiServisi.naslov') })).toBeInTheDocument();
		const card = (await screen.findByRole('link', { name: /nextcloud/ })) as HTMLAnchorElement;
		expect(card.getAttribute('href')).toBe('/services/nextcloud');
		expect(card).toHaveTextContent('oblak.example.hr');
		await waitFor(() => expect(card).toHaveTextContent(t('mojiServisi.zadnjiBackup', { kada: '' }).trim()));
		expect(screen.getByRole('link', { name: /wiki/ })).toHaveTextContent(t('stanje.drift'));
		// bez topologije i najopterećenijih nodeova; nodeovi se ni ne traže (kontroler bi dao 403)
		expect(screen.queryByText(t('pregled.topologija'))).toBeNull();
		expect(
			urls.some((u) => u.startsWith('/api/nodes') || u.startsWith('/api/attention/') || u.startsWith('/api/metrics'))
		).toBe(false);
		// pažnja i povijest samo iz filtriranih API-ja: isti popis pažnje kao za admina, filtriran na poslužitelju
		expect(screen.getByText(t('pregled.pazi'))).toBeInTheDocument();
		expect(await screen.findByText(/backup kasni/)).toBeInTheDocument();
		expect(urls).toEqual(expect.arrayContaining(['/api/services', '/api/drift', '/api/attention']));
		expect(urls.some((u) => u.startsWith('/api/history'))).toBe(true);
	});

	it('tn bira oblik po hrvatskom broju (1, 2–4, ostalo)', () => {
		const forms = [1, 2, 4, 5, 11, 12, 14, 21, 22, 25, 101, 111].map((n) => tn('pregled.nadogradnje', n));
		expect(forms).toEqual([
			'1 servis ima noviju verziju',
			'2 servisa imaju noviju verziju',
			'4 servisa imaju noviju verziju',
			'5 servisa ima noviju verziju',
			'11 servisa ima noviju verziju',
			'12 servisa ima noviju verziju',
			'14 servisa ima noviju verziju',
			'21 servis ima noviju verziju',
			'22 servisa imaju noviju verziju',
			'25 servisa ima noviju verziju',
			'101 servis ima noviju verziju',
			'111 servisa ima noviju verziju'
		]);
		// ključ bez posebnih oblika ostaje kakav jest
		expect(tn('registryji.spremljeno', 1, { commit: 'abc' })).toBe(t('registryji.spremljeno', { commit: 'abc' }));
	});

	it('pažnja nadzora vodi na nodeove', () => {
		const items = fromServer([
			item({ source: 'cluster', kind: 'metrics-disk-low', message: 'disk' }),
			item({ source: 'node', kind: 'metrics-rollout-failed', subject: 'n1', node: 'n1', message: 'x' })
		]);
		expect(items.map((i) => i.href)).toEqual(['/nodes', '/nodes/n1']);
	});
});
