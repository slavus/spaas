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

// Node 25+ ima vlastiti globalni localStorage (bez --localstorage-file neupotrebljiv) koji zasjenjuje jsdomov:
// testovi i kod koriste spremište jsdoma (vitest ga izlaže kao globalThis.jsdom)
const jsdomWindow = (globalThis as { jsdom?: { window: Window } }).jsdom?.window;
if (jsdomWindow) {
	for (const key of ['localStorage', 'sessionStorage'] as const) {
		Object.defineProperty(globalThis, key, { value: jsdomWindow[key], configurable: true, writable: true });
	}
}

// jsdom javlja en-US; testovi rade na hrvatskom kao zadanom jeziku, osim kad ga sami mijenjaju
Object.defineProperty(navigator, 'languages', { value: ['hr-HR'], configurable: true });

// dinamički uvoz: modul sesije (i api.ts) učitava se tek nakon vi.mock iz testne datoteke
beforeEach(async () => {
	const { locale } = await import('#lib/i18n/locale.svelte.ts');
	locale.lang = 'hr';
	try {
		localStorage.removeItem('spaas-lang');
	} catch {
		// bez spremišta
	}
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
