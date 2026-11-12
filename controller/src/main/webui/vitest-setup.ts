import '@testing-library/jest-dom/vitest';
import { beforeEach } from 'vitest';

/** Sva prava na klasteru: testovi komponenti bez provjere prava vide sučelje kao admin klastera. */
export const ADMIN_PERMS = [
	'svc.view',
	'svc.logs',
	'svc.control',
	'svc.deploy',
	'svc.upgrade',
	'svc.env',
	'svc.secrets',
	'svc.backup',
	'svc.restore',
	'svc.create',
	'svc.delete',
	'svc.access',
	'node.view',
	'node.manage',
	'cluster.settings',
	'users.manage',
	'audit.view'
];

// dinamički uvoz: modul sesije (i api.ts) učitava se tek nakon vi.mock iz testne datoteke
beforeEach(async () => {
	const { session } = await import('#lib/session.svelte.ts');
	session.me = {
		username: 'admin',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster: [...ADMIN_PERMS],
		services: {},
		anyService: [...ADMIN_PERMS],
		rbacInvalid: null
	};
	session.viewAsLabel = null;
});
