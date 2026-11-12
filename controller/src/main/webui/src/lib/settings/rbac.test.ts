import { describe, expect, it } from 'vitest';
import type { RoleView, UserView } from '../api';
import { directGrants, matrixDiff, originText, roleIdFor, scopeOptions, scopeText, teamsFrom } from './rbac';

function role(id: string, perms: string[], over: Partial<RoleView> = {}): RoleView {
	return { id, name: id, perms, builtin: false, locked: false, ...over };
}

describe('rbac', () => {
	it('scopeTextAll', () => {
		expect(scopeText('cluster')).toBe('cijeli klaster');
		expect(scopeText('service:nextcloud')).toBe('servis nextcloud');
		expect(scopeText('label:tim=web')).toBe('oznaka tim=web');
		// nepoznat oblik ostaje kakav jest
		expect(scopeText('nesto')).toBe('nesto');
	});

	it('matrixDiffDetectsChanges', () => {
		const before = [
			role('admin', ['svc.view', 'users.manage'], { locked: true, builtin: true }),
			role('dev', ['svc.view', 'svc.logs'], { builtin: true }),
			role('viewer', ['svc.view'], { builtin: true }),
			role('stari', ['svc.view'])
		];
		const after = [
			role('admin', ['svc.view', 'users.manage'], { locked: true, builtin: true }),
			role('dev', ['svc.view', 'svc.secrets'], { builtin: true }),
			role('viewer', ['svc.view'], { builtin: true }),
			role('nova', [])
		];
		expect(matrixDiff(before, after)).toEqual([
			{ role: 'dev', added: ['svc.secrets'], removed: ['svc.logs'] },
			{ role: 'nova', added: [], removed: [], created: true },
			{ role: 'stari', added: [], removed: ['svc.view'], deleted: true }
		]);
		expect(matrixDiff(before, before)).toEqual([]);
	});

	it('izravne dodjele, porijeklo i opsezi', () => {
		const u = {
			grants: [
				{ role: 'dev', scope: 'cluster', origin: 'izravno' },
				{ role: 'owner', scope: 'service:wiki', origin: 'LDAP cn=wiki,ou=g' },
				{ role: 'owner', scope: 'service:odoo', origin: 'app.yml' }
			]
		} as UserView;
		expect(directGrants(u)).toEqual([{ role: 'dev', scope: 'cluster' }]);
		expect(originText('izravno')).toBe('');
		expect(originText('LDAP cn=wiki,ou=g')).toBe('cn=wiki,ou=g');
		expect(originText('app.yml')).toBe('app.yml');

		expect(teamsFrom([{ labels: { tim: 'web' } }, { labels: { tim: 'office' } }, {}], ['label:tim=web', 'label:tim=ops', 'cluster'])).toEqual(
			['office', 'ops', 'web']
		);
		expect(scopeOptions(['wiki'], ['web']).map((o) => o.value)).toEqual(['cluster', 'service:wiki', 'label:tim=web']);
	});

	it('id nove uloge iz imena', () => {
		expect(roleIdFor('Računovođa Šef', [])).toBe('racunovoda-sef');
		expect(roleIdFor('dev', ['dev'])).toBe('dev-2');
		// id mora početi slovom i imati barem dva znaka
		expect(roleIdFor('1', [])).toMatch(/^[a-z][a-z0-9-]{1,31}$/);
	});
});
