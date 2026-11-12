import { describe, expect, it } from 'vitest';
import { can, canAnyService, canCluster, canResolveDrift, canSettings, viewingAs, type Me } from './access';

function me(over: Partial<Me> = {}): Me {
	return {
		username: 'ana',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster: [],
		services: {},
		anyService: [],
		rbacInvalid: null,
		...over
	};
}

describe('access', () => {
	it('canRespectsScopes', () => {
		const ana = me({
			services: { nextcloud: ['svc.view', 'svc.control', 'svc.env'], wiki: ['svc.view'] },
			anyService: ['svc.view', 'svc.control', 'svc.env', 'svc.create']
		});
		expect(can(ana, 'svc.control', 'nextcloud')).toBe(true);
		expect(can(ana, 'svc.control', 'wiki')).toBe(false);
		// nevidljiv servis i pravo bez servisa (opseg cijeli klaster)
		expect(can(ana, 'svc.view', 'odoo')).toBe(false);
		expect(can(ana, 'svc.control')).toBe(false);
		expect(canAnyService(ana, 'svc.create')).toBe(true);
		expect(canAnyService(ana, 'svc.delete')).toBe(false);

		// prava na klasteru vrijede na svakom servisu
		const op = me({ cluster: ['svc.view', 'svc.delete', 'node.view'] });
		expect(can(op, 'svc.delete', 'bilo-koji')).toBe(true);
		expect(can(op, 'svc.delete')).toBe(true);
		expect(canAnyService(op, 'svc.delete')).toBe(true);

		// bez učitanog korisnika nema prava
		expect(can(null, 'svc.view', 'nextcloud')).toBe(false);
		expect(canCluster(undefined, 'node.view')).toBe(false);
		expect(canAnyService(null, 'svc.create')).toBe(false);
	});

	it('clusterOnlyPermsIgnoreServiceGrants', () => {
		// vlastita uloga s node.view dodijeljena na servis ne daje pregled nodeova
		const u = me({
			services: { nextcloud: ['svc.view', 'node.view', 'node.manage', 'cluster.settings', 'users.manage', 'audit.view'] },
			anyService: ['svc.view', 'node.view', 'node.manage', 'cluster.settings', 'users.manage', 'audit.view']
		});
		for (const p of ['node.view', 'node.manage', 'cluster.settings', 'users.manage', 'audit.view']) {
			expect(can(u, p, 'nextcloud'), p).toBe(false);
			expect(canCluster(u, p), p).toBe(false);
			expect(canAnyService(u, p), p).toBe(false);
		}
		expect(canSettings(u)).toBe(false);
		expect(canSettings(me({ cluster: ['audit.view'] }))).toBe(true);
	});

	it('drift: servis traži svc.deploy na servisu, Caddy i node cluster.settings', () => {
		const dev = me({ services: { a: ['svc.view', 'svc.deploy'] } });
		expect(canResolveDrift(dev, { kind: 'service', subject: 'a' })).toBe(true);
		expect(canResolveDrift(dev, { kind: 'service', subject: 'b' })).toBe(false);
		expect(canResolveDrift(dev, { kind: 'caddy', subject: 'edge' })).toBe(false);
		expect(canResolveDrift(me({ cluster: ['cluster.settings'] }), { kind: 'node', subject: 'n1' })).toBe(true);
	});

	it('prikaži kao', () => {
		expect(viewingAs(me())).toBe(false);
		expect(viewingAs(me({ viewAs: 'marko' }))).toBe(true);
		expect(viewingAs(null)).toBe(false);
	});
});
