import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { goto } from '$app/navigation';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

const TOKEN = 'Zr3kq0lU8rB9_eP2w-QmVtYxN4cH7aJdLs6fGiK1oT0';
type Call = { method: string; url: string; headers: Record<string, string>; body: unknown };

function stub(responses: Record<string, Response[]>) {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			calls.push({
				method: init?.method ?? 'GET',
				url,
				headers: (init?.headers ?? {}) as Record<string, string>,
				body: init?.body ? JSON.parse(String(init.body)) : null
			});
			return responses[url]?.shift() ?? new Response(JSON.stringify({ error: 'neočekivan poziv' }), { status: 500 });
		})
	);
	return calls;
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });
const INFO = {
	sshPublicKey: 'ssh-ed25519 AAAAC3NzaKontroler',
	basePath: '/services',
	edgeAddress: 'host.docker.internal',
	dnsProviders: [{ id: 'hetzner', envKeys: ['DNS_API_TOKEN'] }]
};

async function type(label: string, value: string) {
	await fireEvent.input(screen.getByLabelText(label, { exact: false }), { target: { value } });
}

const next = () => fireEvent.click(screen.getByRole('button', { name: t('postavljanje.dalje') }));

afterEach(() => {
	vi.unstubAllGlobals();
	vi.mocked(goto).mockClear();
	sessionStorage.clear();
	history.replaceState(null, '', '/');
});

describe('postavljanje', () => {
	it('withoutTokenExplains', async () => {
		const calls = stub({});
		history.replaceState(null, '', '/setup');
		render(Page);
		expect(await screen.findByText(t('postavljanje.bezTokena'))).toBeTruthy();
		expect(calls).toEqual([]);
	});

	it('wizardSshRepoNeedsConfirmedFingerprint', async () => {
		const calls = stub({
			'/api/setup': [json(INFO), json({ restart: true, caddy: 'started', caddyError: null }, 202)],
			'/api/setup/repo-probe': [
				json({ hostKey: 'ssh-ed25519 AAAAgit', fingerprint: 'SHA256:gitotisak', reachable: null, authFailed: null, error: null }),
				json({ hostKey: 'ssh-ed25519 AAAAgit', fingerprint: 'SHA256:gitotisak', reachable: true, authFailed: false, error: null })
			],
			'/api/public': [json({ setupRequired: false, defaultLanguage: 'en' })]
		});
		history.replaceState(null, '', `/setup#${TOKEN}`);
		render(Page);

		await screen.findByText(t('postavljanje.k1'), { selector: 'li' });
		// token je u zaglavlju i nestao je iz adresne trake
		expect(location.hash).toBe('');
		expect(calls[0].url).toBe('/api/setup');
		expect(calls[0].headers['X-Spaas-Setup-Token']).toBe(TOKEN);

		await type(t('klaster.baznaDomena'), 'apps.example.hr');
		await type(t('klaster.acmeEmail'), 'ops@example.hr');
		await next();
		await type('DNS_API_TOKEN', 'dns-tajna');
		await next();

		await type(t('postavljanje.repo'), 'git@git.example.hr:infra/klaster.git');
		await fireEvent.click(screen.getByRole('button', { name: t('postavljanje.dohvatiOtisak') }));
		expect(await screen.findByTestId('setup-fingerprint')).toHaveProperty('textContent', 'SHA256:gitotisak');
		const dalje = screen.getByRole('button', { name: t('postavljanje.dalje') }) as HTMLButtonElement;
		expect(dalje.disabled).toBe(true);
		await fireEvent.click(screen.getByLabelText(t('klaster.gitOtisakPotvrdi')));
		await fireEvent.click(screen.getByRole('button', { name: t('postavljanje.provjeri') }));
		await screen.findByText(t('postavljanje.pristupOk'));
		expect(calls.filter((c) => c.url === '/api/setup/repo-probe').map((c) => c.body)).toEqual([
			{ repo: 'git@git.example.hr:infra/klaster.git', hostKey: null },
			{ repo: 'git@git.example.hr:infra/klaster.git', hostKey: 'ssh-ed25519 AAAAgit' }
		]);
		expect(dalje.disabled).toBe(false);
		await next();

		await type(t('postavljanje.lozinka'), 'dugacka-lozinka-123');
		await type(t('postavljanje.lozinka2'), 'dugacka-lozinka-123');
		await next();
		await fireEvent.click(screen.getByRole('button', { name: t('postavljanje.postavi') }));

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/login'));
		const post = calls.find((c) => c.method === 'POST' && c.url === '/api/setup')!;
		expect(post.headers['X-Spaas-Setup-Token']).toBe(TOKEN);
		expect(post.body).toMatchObject({
			baseDomain: 'apps.example.hr',
			tls: 'dns',
			dnsProvider: 'hetzner',
			dnsValues: { DNS_API_TOKEN: 'dns-tajna' },
			repoHostKey: 'ssh-ed25519 AAAAgit',
			adminPassword: 'dugacka-lozinka-123'
		});
		expect(JSON.stringify(post.body)).not.toContain(TOKEN);
	});

	it('finishedShowsLoginLink', async () => {
		stub({ '/api/setup': [json({ error: 'Ne postoji' }, 404)] });
		history.replaceState(null, '', `/setup#${TOKEN}`);
		render(Page);
		expect(await screen.findByText(t('postavljanje.gotovo'))).toBeTruthy();
	});
});
