import { describe, expect, it } from 'vitest';
import type { NodeSummary, ServiceSummary } from '#lib/api.ts';
import { layout, role } from '#lib/topology.ts';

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
