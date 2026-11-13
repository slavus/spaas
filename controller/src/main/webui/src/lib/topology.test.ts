import { describe, expect, it } from 'vitest';
import { fireEvent, render, screen, within } from '@testing-library/svelte';
import type { NodeSummary, ServiceSummary } from '#lib/api.ts';
import type { AttentionItem, NodeLoad } from '#lib/metrics.ts';
import { t } from '#lib/i18n/t.ts';
import { layout, nodeAlert, role } from '#lib/topology.ts';
import Topology from '#lib/Topology.svelte';
import { session } from '#lib/session.svelte.ts';
import type { Me } from '#lib/access.ts';

const node = (name: string, edge = false): NodeSummary => ({
	name,
	address: '10.0.0.' + name.length,
	edge,
	basePath: '/services',
	services: []
});

const svc = (name: string, nodeName: string, extra: Partial<ServiceSummary> = {}): ServiceSummary => ({
	name,
	node: nodeName,
	domain: null,
	state: 'ok',
	containers: [{ name: 'app', image: 'x', backup: 'files', detected: 'files' }],
	attention: [],
	...extra
});

describe('topologija', () => {
	it('edge je prvi, nodeovi bez servisa su posebno', () => {
		const v = layout([node('n2'), node('n1'), node('edge', true)], [svc('a', 'n2'), svc('b', 'edge')], 'all');
		expect(v.used.map((u) => u.node.name)).toEqual(['edge', 'n2']);
		expect(v.empty.map((n) => n.name)).toEqual(['n1']);
	});

	it('filter izloženi i treba pažnju', () => {
		const services = [
			svc('javni', 'n1', { domain: 'x.example.hr' }),
			svc('drift', 'n1', { state: 'drift' }),
			svc('backup', 'n1', { attention: [{ kind: 'backup-failed', severity: 'error', message: 'backup nije uspio' }] }),
			svc('miran', 'n1')
		];
		expect(layout([node('n1')], services, 'exposed').used[0].services.map((s) => s.name)).toEqual(['javni']);
		expect(layout([node('n1')], services, 'attention').used[0].services.map((s) => s.name)).toEqual([
			'backup',
			'drift'
		]);
	});

	it('uloge kontejnera iz strategije backupa i izloženosti', () => {
		expect(
			role(
				{
					name: 'db',
					image: 'postgres',
					backup: 'postgres',
					detected: 'postgres'
				},
				'web'
			)
		).toBe('db');
		expect(role({ name: 'r', image: 'redis', backup: 'redis', detected: 'redis' }, 'web')).toBe('cache');
		expect(role({ name: 'web', image: 'nginx', backup: 'none', detected: 'none' }, 'web')).toBe('app');
		expect(role({ name: 'cron', image: 'x', backup: 'none', detected: 'none' }, 'web')).toBe('worker');
	});
});

const load = (n: string, over: Partial<NodeLoad> = {}): NodeLoad => ({
	node: n,
	cpu: 10,
	mem: 20,
	disk: 30,
	state: 'ok',
	...over
});

const nodeItem = (n: string, kind: string, severity: AttentionItem['severity']): AttentionItem => ({
	key: `node:${kind}:${n}`,
	source: 'node',
	kind,
	severity,
	subject: n,
	node: n,
	driftKind: null,
	ref: null,
	message: kind,
	since: ''
});

describe('topologija s metrikama', () => {
	it('nodeAlert: nedostupan i prag error crveni, prag warn narančast', () => {
		expect(nodeAlert(load('a', { state: 'unreachable' }), [])).toBe('err');
		expect(nodeAlert(load('a'), [nodeItem('a', 'node-disk', 'error')])).toBe('err');
		expect(nodeAlert(load('a'), [nodeItem('a', 'node-cpu', 'warn')])).toBe('warn');
		expect(nodeAlert(load('a'), [nodeItem('b', 'node-cpu', 'error')])).toBeNull();
		expect(nodeAlert(undefined, [])).toBeNull();
	});

	it('topologyNodeRedWhenUnreachable: crveni okvir, mini trake CPU i RAM', () => {
		render(Topology, {
			nodes: [node('edge', true), node('n1'), node('n2')],
			services: [svc('a', 'n1'), svc('b', 'n2'), svc('c', 'edge')],
			baseDomain: 'x.hr',
			load: { n1: load('n1', { state: 'unreachable', cpu: null, mem: null }), n2: load('n2', { cpu: 80 }) },
			attention: [nodeItem('n2', 'node-mem', 'warn')]
		});
		const n1 = screen.getByTestId('tp-node-n1');
		const n2 = screen.getByTestId('tp-node-n2');
		expect(n1).toHaveClass('err');
		expect(n2).toHaveClass('warn');
		expect(screen.getByTestId('tp-node-edge')).not.toHaveClass('err');
		const bars = within(n2).getAllByRole('img');
		// postotak iz Intl ima tvrdi razmak
		expect(bars.map((b) => b.getAttribute('aria-label')?.replace(/ /g, ' '))).toEqual([
			t('topologija.miniCpu', { v: '80 %' }),
			t('topologija.miniRam', { v: '20 %' })
		]);
	});

	it('filter „treba pažnju“ uključuje node sa stavkom praga', async () => {
		render(Topology, {
			nodes: [node('n1'), node('n2')],
			services: [svc('a', 'n1'), svc('b', 'n2')],
			baseDomain: 'x.hr',
			attention: [nodeItem('n2', 'node-disk', 'error')]
		});
		await fireEvent.click(screen.getByLabelText(t('topologija.pazi')));
		expect(screen.queryByTestId('tp-node-n1')).toBeNull();
		expect(screen.getByTestId('tp-node-n2')).toBeInTheDocument();
	});

	it('topologyWireShowsRps', () => {
		render(Topology, { nodes: [node('edge', true)], services: [], baseDomain: 'x.hr', rps: 12.34 });
		expect(screen.getByTestId('tp-wire-rps')).toHaveTextContent(t('topologija.rps', { v: '12' }));
	});

	it('caddyBoxShowsCertDays', () => {
		render(Topology, {
			nodes: [node('edge', true)],
			services: [],
			baseDomain: 'x.hr',
			certDays: { 'a.x.hr': 61, 'b.x.hr': 70 }
		});
		expect(screen.getByTestId('tp-cert')).toHaveTextContent(t('topologija.cert', { domena: '*.x.hr', n: 61 }));
	});
});

describe('topologija s pragovima', () => {
	it('mini traka narančasta prema pragu noda', () => {
		render(Topology, {
			nodes: [node('n1'), node('n2')],
			services: [svc('a', 'n1'), svc('b', 'n2')],
			baseDomain: 'x.hr',
			load: { n1: load('n1', { cpu: 80 }), n2: load('n2', { cpu: 80 }) },
			thresholds: { n1: { cpu: 90, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 } }
		});
		expect(screen.getByTestId('tp-node-n1').querySelector('.mbar.hot')).toBeNull();
		expect(screen.getByTestId('tp-node-n2').querySelector('.mbar.hot')).not.toBeNull();
	});
});

describe('topologija: istekao certifikat', () => {
	it('Caddy kutija piše „istekao“', () => {
		render(Topology, { nodes: [node('edge', true)], services: [], baseDomain: 'x.hr', certDays: { 'a.x.hr': -2 } });
		expect(screen.getByTestId('tp-cert')).toHaveTextContent(t('topologija.certIstekao', { domena: '*.x.hr', n: 2 }));
		expect(screen.getByTestId('tp-cert')).toHaveClass('expired');
	});
});

describe('podnožje topologije', () => {
	const who = (cluster: string[]): Me => ({
		username: 'ana',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster,
		services: {},
		anyService: [],
		rbacInvalid: null
	});

	it('footerShowsNetworkRuntimeEdge', () => {
		session.me = who(['node.view']);
		render(Topology, {
			nodes: [node('hel01'), node('fsn01', true)],
			services: [],
			baseDomain: 'x.hr',
			mode: 'swarm',
			runtime: 'docker'
		});
		const foot = screen.getByTestId('tp-foot');
		expect(foot).toHaveTextContent(
			[
				t('topologijaPodnozje.mreza', { v: 'swarm' }),
				t('topologijaPodnozje.runtime', { v: 'docker' }),
				t('topologijaPodnozje.edge', { v: 'fsn01' })
			].join(t('topologijaPodnozje.razdjelnik'))
		);
		// vrijednosti su istaknute
		expect([...foot.querySelectorAll('b')].map((b) => b.textContent)).toEqual(['swarm', 'docker', 'fsn01']);
		session.me = null;
	});

	it('footerOmitsUnknownPartsAndIsolatesValues', () => {
		// bez node.view nema edge noda, a mreža se još učitava: nepoznati dijelovi se izostavljaju (ne „edge ?“)
		session.me = who([]);
		const partial = render(Topology, { nodes: [], services: [], baseDomain: 'x.hr', mode: null, runtime: 'docker' });
		const foot = screen.getByTestId('tp-foot');
		expect(foot).toHaveTextContent(t('topologijaPodnozje.runtime', { v: 'docker' }));
		expect(foot.textContent).not.toContain('?');
		expect(foot).not.toHaveTextContent(t('topologijaPodnozje.edge', { v: '' }).trim());
		expect([...foot.querySelectorAll('b')].map((b) => b.textContent)).toEqual(['docker']);
		partial.unmount();

		// vrijednosti su izolirane za dvosmjerni tekst (arapski)
		session.me = who(['node.view']);
		render(Topology, { nodes: [node('fsn01', true)], services: [], baseDomain: 'x.hr', mode: 'swarm', runtime: 'docker' });
		const full = screen.getByTestId('tp-foot');
		expect([...full.querySelectorAll('b > bdi')].map((b) => b.textContent)).toEqual(['swarm', 'docker', 'fsn01']);
		session.me = null;
	});

	it('editLinkOnlyWithClusterSettings', () => {
		session.me = who(['node.view']);
		const first = render(Topology, { nodes: [node('fsn01', true)], services: [], baseDomain: 'x.hr', mode: 'wireguard' });
		expect(screen.queryByRole('link', { name: t('topologijaPodnozje.uredi') })).toBeNull();
		first.unmount();
		session.me = who(['node.view', 'cluster.settings']);
		render(Topology, { nodes: [node('fsn01', true)], services: [], baseDomain: 'x.hr', mode: 'wireguard' });
		expect(screen.getByRole('link', { name: t('topologijaPodnozje.uredi') })).toHaveAttribute(
			'href',
			'/settings/cluster#mreza'
		);
		session.me = null;
	});
});
