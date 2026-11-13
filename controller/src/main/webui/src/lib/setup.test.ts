import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, type SetupRepoProbe } from './api';
import {
	SETUP_HEADER,
	canFinish,
	domainStepReady,
	gitReady,
	setupRequest,
	tokenFromFragment,
	waitForRestart,
	type SetupForm
} from './setup';

const TOKEN = 'Zr3kq0lU8rB9_eP2w-QmVtYxN4cH7aJdLs6fGiK1oT0';

function form(over: Partial<SetupForm> = {}): SetupForm {
	return {
		baseDomain: ' Apps.Example.HR ',
		acmeEmail: ' ops@example.hr ',
		tls: 'dns',
		dnsProvider: 'hetzner',
		dnsValues: { DNS_API_TOKEN: 'tajna' },
		git: { repo: ' git@git.example.hr:infra/klaster.git ', probe: null, confirmed: false },
		adminPassword: 'dugacka-lozinka-123',
		adminPassword2: 'dugacka-lozinka-123',
		language: 'en',
		publicAddress: ' 203.0.113.10 ',
		...over
	};
}

const PROBE: SetupRepoProbe & { repo: string } = {
	repo: 'git@git.example.hr:infra/klaster.git',
	hostKey: 'ssh-ed25519 AAAAC3Nza',
	fingerprint: 'SHA256:abc',
	reachable: null,
	authFailed: null,
	error: null
};

describe('setup', () => {
	afterEach(() => {
		vi.unstubAllGlobals();
	});

	it('tokenFromFragmentToHeader', async () => {
		expect(tokenFromFragment(`#${TOKEN}`)).toBe(TOKEN);
		expect(tokenFromFragment('')).toBeNull();
		expect(tokenFromFragment('#')).toBeNull();
		expect(tokenFromFragment('#kratko')).toBeNull();
		expect(tokenFromFragment(`#${TOKEN}&x=<script>`)).toBeNull();

		const calls: { url: string; init: RequestInit }[] = [];
		vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
			calls.push({ url, init });
			return new Response(JSON.stringify({ sshPublicKey: 'ssh-ed25519 K', basePath: '/services', edgeAddress: 'h', dnsProviders: [] }), {
				status: 200
			});
		});
		const info = await api.setupInfo(TOKEN);
		expect(info.basePath).toBe('/services');
		expect(calls).toHaveLength(1);
		// token samo u zaglavlju, nikad u URL-u
		expect(calls[0].url).toBe('/api/setup');
		expect(calls[0].url).not.toContain(TOKEN);
		expect((calls[0].init.headers as Record<string, string>)[SETUP_HEADER]).toBe(TOKEN);

		await api.setupProbe(TOKEN, 'git@h:r.git', null);
		expect(calls[1].url).toBe('/api/setup/repo-probe');
		expect((calls[1].init.headers as Record<string, string>)[SETUP_HEADER]).toBe(TOKEN);
		expect(String(calls[1].init.body)).not.toContain(TOKEN);
	});

	it('wrongTokenDoesNotRedirectToLogin', async () => {
		vi.stubGlobal('fetch', async () => new Response(JSON.stringify({ error: 'x', code: 'SETUP_TOKEN_INVALID' }), { status: 401 }));
		await expect(api.setupInfo('kriv')).rejects.toMatchObject({ status: 401, code: 'SETUP_TOKEN_INVALID' });
	});

	it('fingerprintMustBeConfirmed', () => {
		const repo = PROBE.repo;
		expect(gitReady({ repo, probe: null, confirmed: false })).toBe(false);
		expect(gitReady({ repo, probe: PROBE, confirmed: false })).toBe(false);
		expect(gitReady({ repo, probe: PROBE, confirmed: true })).toBe(true);
		// otisak druge adrese ne vrijedi
		expect(gitReady({ repo: 'git@drugi.hr:x.git', probe: PROBE, confirmed: true })).toBe(false);
		// odbijen deploy ključ: ne može dalje dok se ključ ne doda
		expect(gitReady({ repo, probe: { ...PROBE, reachable: false, authFailed: true }, confirmed: true })).toBe(false);
		// file:// (razvoj) nema host ključa
		const file = { ...PROBE, repo: 'file:///tmp/r.git', hostKey: null, fingerprint: null };
		expect(gitReady({ repo: 'file:///tmp/r.git', probe: file, confirmed: false })).toBe(true);

		const f = form({ git: { repo, probe: PROBE, confirmed: false } });
		expect(canFinish(f)).toBe(false);
		f.git.confirmed = true;
		expect(canFinish(f)).toBe(true);
		expect(setupRequest(f)).toEqual({
			baseDomain: 'apps.example.hr',
			acmeEmail: 'ops@example.hr',
			tls: 'dns',
			dnsProvider: 'hetzner',
			dnsValues: { DNS_API_TOKEN: 'tajna' },
			repo,
			repoHostKey: 'ssh-ed25519 AAAAC3Nza',
			adminPassword: 'dugacka-lozinka-123',
			language: 'en',
			publicAddress: '203.0.113.10'
		});
		expect(canFinish({ ...f, adminPassword2: 'druga' })).toBe(false);
		expect(canFinish({ ...f, dnsValues: { DNS_API_TOKEN: ' ' } })).toBe(false);
		// interni CA: bez DNS providera
		const internal = setupRequest({ ...f, tls: 'internal', dnsValues: {} });
		expect(internal.dnsProvider).toBeNull();
		expect(internal.dnsValues).toEqual({});
		expect(canFinish({ ...f, tls: 'internal', dnsValues: {} })).toBe(true);
		// javna adresa edgea (WireGuard endpoint ostalih nodeova) je obavezna i ne smije biti adresa samo ovog hosta
		for (const bad of ['', 'host.docker.internal', 'localhost', '127.0.0.1', 'edge:51820', 'a b']) {
			expect(domainStepReady({ ...f, publicAddress: bad }), bad).toBe(false);
		}
		expect(domainStepReady({ ...f, publicAddress: 'edge.example.hr' })).toBe(true);
	});

	it('waitsForRestart', async () => {
		// stvarni slijed: stari proces već kaže setupRequired:false (postavljanje je gotovo, izlaz slijedi za ~1 s),
		// zatim kontroler ne odgovara, zatim novi proces (drugi bootId)
		const answers: ({ setupRequired: boolean; bootId: string } | Error)[] = [
			{ setupRequired: false, bootId: 'stari' },
			{ setupRequired: false, bootId: 'stari' },
			new Error('kontroler se ponovno pokreće'),
			new Error('i dalje'),
			{ setupRequired: false, bootId: 'novi' }
		];
		let calls = 0;
		const sleeps: number[] = [];
		const ok = await waitForRestart(
			'stari',
			async () => {
				const a = answers[Math.min(calls++, answers.length - 1)];
				if (a instanceof Error) throw a;
				return { ...a, defaultLanguage: 'hr' };
			},
			async (ms) => {
				sleeps.push(ms);
			},
			60_000
		);
		expect(ok).toBe(true);
		expect(calls).toBe(5);
		expect(sleeps.every((s) => s > 0)).toBe(true);

		// stari proces nikad ne izađe: nakon roka false (GUI kaže što provjeriti)
		let now = 0;
		const never = await waitForRestart(
			'stari',
			async () => ({ setupRequired: false, bootId: 'stari', defaultLanguage: 'hr' }),
			async (ms) => {
				now += ms;
			},
			10_000,
			() => now
		);
		expect(never).toBe(false);
	});
});
