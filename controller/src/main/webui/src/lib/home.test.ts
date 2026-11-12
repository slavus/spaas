import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/svelte';
import type { Drift, Issue, NodeSummary, ServiceSummary } from '#lib/api.ts';
import { t, tn } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { attentionItems, clusterSummary } = await import('./home');
const { default: Page } = await import('../routes/+page.svelte');

function node(name: string, over: Partial<NodeSummary> = {}): NodeSummary {
	return { name, address: `198.51.100.${name.length}`, edge: false, basePath: '/services', services: [], ...over };
}

function svc(name: string, over: Partial<ServiceSummary> = {}): ServiceSummary {
	return { name, node: 'n1', domain: null, state: 'ok', containers: [], ...over };
}

function stubApi(data: {
	nodes: NodeSummary[];
	services: ServiceSummary[];
	drifts?: Drift[];
	attention?: Record<string, Issue[]>;
}) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			let body: unknown = {};
			if (url === '/api/nodes') body = data.nodes;
			else if (url === '/api/services') body = data.services;
			else if (url === '/api/drift') body = data.drifts ?? [];
			else if (url.startsWith('/api/history')) body = { commits: [], running: [] };
			else if (url === '/api/attention/nodes') body = data.attention ?? {};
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
			services: [
				svc('wiki', { attention: [{ kind: 'backup-failed', severity: 'error', message: 'backup nije uspio: disk pun' }] }),
				svc('ok-servis')
			],
			attention: { n1: [{ kind: 'wg-handshake', severity: 'warn', message: 'WireGuard handshake star 5 min' }] }
		});
		render(Page);
		const backup = await screen.findByText(/backup nije uspio: disk pun/);
		expect(backup.closest('.att')?.querySelector('a')?.getAttribute('href')).toBe('/services/wiki?tab=backup');
		const nodeItem = await screen.findByText(/WireGuard handshake star 5 min/);
		expect(nodeItem.closest('.att')?.querySelector('a')?.getAttribute('href')).toBe('/nodes/n1');
		// prazno stanje se ne prikazuje kad ima stavki
		expect(screen.queryByText(t('pregled.paziPrazno'))).toBeNull();
	});

	it('attentionItems: svi izvori, redoslijed drift, neuspjelo, backup, node', () => {
		const items = attentionItems(
			[
				{ kind: 'service', subject: 'd', node: 'n1', detectedAt: '', diff: '', files: [], acceptBlocked: null },
				{ kind: 'caddy', subject: 'edge', node: 'edge', detectedAt: '', diff: '', files: [], acceptBlocked: null },
				{ kind: 'node', subject: 'n1', node: 'n1', detectedAt: '', diff: '', files: [], acceptBlocked: null }
			],
			[
				svc('f', { state: 'apply-failed' }),
				svc('w', {
					attention: [
						{ kind: 'backup-late', severity: 'warn', message: 'a' },
						{ kind: 'upgrade-failed', severity: 'error', message: 'b' },
						{ kind: 'move-interrupted', severity: 'warn', message: 'c' },
						{ kind: 'kept-dir', severity: 'warn', message: 'd' }
					]
				})
			],
			{ n1: [{ kind: 'k', severity: 'error', message: 'm' }] }
		);
		expect(items.filter((i) => i.kind === 'drift').map((i) => `${i.driftKind}:${i.subject}`)).toEqual([
			'service:d',
			'caddy:edge',
			'node:n1'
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
			'node:/nodes/n1'
		]);
	});

	it('attentionCountsUpgrades: jedna stavka za sve servise s novom verzijom, zelena LED', async () => {
		const up = { container: 'app', tag: '2.0', kind: 'MAJOR' as const };
		const services = [svc('a', { upgrade: up }), svc('b', { upgrade: up }), svc('c', { upgrade: null })];
		const items = attentionItems([], services, {});
		expect(items).toHaveLength(1);
		expect(items[0]).toMatchObject({
			kind: 'upgrade',
			severity: 'info',
			text: '2 servisa imaju noviju verziju',
			href: '/services?filter=upgrade'
		});
		expect(attentionItems([], [svc('c')], {})).toEqual([]);
		// nodeDriftNotDuplicatedInAttention: drift noda zamjenjuje stavku profile-drift tog noda, ostale ostaju
		const nodeDrift = {
			kind: 'node' as const,
			subject: 'n1',
			node: 'n1',
			detectedAt: '2026-11-11T10:00:00Z',
			diff: '',
			files: ['packages/htop'],
			acceptBlocked: null
		};
		const issues = {
			n1: [
				{ kind: 'profile-drift', severity: 'warn', message: 'node odstupa od profila: 1 razlika' },
				{ kind: 'wg-handshake', severity: 'warn', message: 'handshake star' }
			],
			n2: [{ kind: 'profile-drift', severity: 'warn', message: 'n2 odstupa' }]
		};
		const deduped = attentionItems([nodeDrift], [], issues);
		expect(deduped.map((i) => `${i.kind}:${i.subject}:${i.text ?? ''}`)).toEqual([
			'drift:n1:',
			'node:n1:handshake star',
			'node:n2:n2 odstupa'
		]);
		expect(attentionItems([], [svc('a', { upgrade: up })], {})[0].text).toBe('1 servis ima noviju verziju');

		stubApi({ nodes: [node('n1')], services });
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
		expect(urls.some((u) => u.startsWith('/api/nodes') || u.startsWith('/api/attention'))).toBe(false);
		// pažnja i povijest samo iz filtriranih API-ja
		expect(screen.getByText(t('pregled.pazi'))).toBeInTheDocument();
		expect(urls).toEqual(expect.arrayContaining(['/api/services', '/api/drift']));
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
});
