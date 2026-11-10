import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/svelte';
import type { Drift, Issue, NodeSummary, ServiceSummary } from '#lib/api.ts';
import { t } from '#lib/i18n/t.ts';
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
				svc('wiki', { attention: ['backup nije uspio: disk pun'] }),
				svc('ok-servis')
			],
			attention: { n1: [{ kind: 'wg-handshake', severity: 'warn', message: 'WireGuard handshake star 5 min' }] }
		});
		render(Page);
		const backup = await screen.findByText(/backup nije uspio: disk pun/);
		expect(backup.closest('.att')?.querySelector('a')?.getAttribute('href')).toBe('/services/wiki');
		const nodeItem = await screen.findByText(/WireGuard handshake star 5 min/);
		expect(nodeItem.closest('.att')?.querySelector('a')?.getAttribute('href')).toBe('/nodes/n1');
		// prazno stanje se ne prikazuje kad ima stavki
		expect(screen.queryByText(t('pregled.paziPrazno'))).toBeNull();
	});

	it('attentionItems: svi izvori, redoslijed drift, neuspjelo, backup, node', () => {
		const items = attentionItems(
			[{ service: 'd', node: 'n1', detectedAt: '', diff: '' }],
			[svc('f', { state: 'apply-failed' }), svc('w', { attention: ['a', 'b'] })],
			{ n1: [{ kind: 'k', severity: 'error', message: 'm' }] }
		);
		expect(items.map((i) => `${i.kind}:${i.href}`)).toEqual([
			'drift:/history?drift=d',
			'failed:/services/f',
			'backup:/services/w',
			'backup:/services/w',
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
			text: t('pregled.nadogradnje', { n: 2 }),
			href: '/services?filter=upgrade'
		});
		expect(t('pregled.nadogradnje', { n: 2 })).toBe('2 servisa ima noviju verziju');
		expect(attentionItems([], [svc('c')], {})).toEqual([]);

		stubApi({ nodes: [node('n1')], services });
		render(Page);
		const line = await screen.findByText('2 servisa ima noviju verziju');
		const att = line.closest('.att') as HTMLElement;
		expect(att.querySelector('.led.ok')).not.toBeNull();
		expect(att.querySelector('a')?.getAttribute('href')).toBe('/services?filter=upgrade');
	});
});
