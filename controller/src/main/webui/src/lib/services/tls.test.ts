import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

const { goto } = vi.hoisted(() => ({ goto: vi.fn() }));
vi.mock('$app/navigation', () => ({ goto }));

const { default: TlsTab } = await import('./TlsTab.svelte');

type Call = { method: string; url: string };

const CERT = {
	container: 'ldap',
	names: ['ldap.example.com', 'ldap2.example.com'],
	format: 'pem',
	node: 'node-1',
	issuer: 'acme-v02.api.letsencrypt.org-directory',
	notAfter: '2027-01-01T00:00:00Z',
	deliveredAt: '2026-11-01T10:00:00Z',
	error: 'Isporuka certifikata nije uspjela: veza',
	reloadError: null
};

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(certs: unknown[] = [CERT]): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url });
			if (url === '/api/services/demo/tls' && method === 'GET') return json({ certs });
			if (url === '/api/services/demo/tls/deliver' && method === 'POST') return json({ jobId: 'j1' });
			return json({});
		})
	);
	return calls;
}

function me(perms: string[], viewAs: string | null = null) {
	session.me = {
		username: 'ana',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs,
		cluster: [],
		services: { demo: perms },
		anyService: perms,
		rbacInvalid: null
	};
}

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

describe('kartica TLS', () => {
	it('prikazuje imena, izdavatelja, istek, node, isporuku i grešku', async () => {
		stub();
		me(['svc.view', 'svc.deploy']);
		render(TlsTab, { service: 'demo' });
		expect(await screen.findByText('ldap.example.com, ldap2.example.com')).toBeInTheDocument();
		expect(screen.getByText(/letsencrypt/)).toBeInTheDocument();
		expect(screen.getByText('node-1')).toBeInTheDocument();
		expect(screen.getByText(/nije uspjela: veza/)).toBeInTheDocument();
		expect(screen.getByText('pem')).toBeInTheDocument();
	});

	it('„Isporuči sada“ pokreće posao i otvara ga', async () => {
		const calls = stub();
		me(['svc.view', 'svc.deploy']);
		render(TlsTab, { service: 'demo' });
		await fireEvent.click(await screen.findByRole('button', { name: t('tls.isporuciSada') }));
		await vi.waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j1'));
		expect(calls.some((c) => c.method === 'POST' && c.url === '/api/services/demo/tls/deliver')).toBe(true);
	});

	it('bez svc.deploy nema gumba; u „prikaži kao“ je onemogućen', async () => {
		stub();
		me(['svc.view']);
		const { unmount } = render(TlsTab, { service: 'demo' });
		await screen.findByText('node-1');
		expect(screen.queryByRole('button', { name: t('tls.isporuciSada') })).toBeNull();
		unmount();
		me(['svc.view', 'svc.deploy'], 'ivo');
		render(TlsTab, { service: 'demo' });
		expect(await screen.findByRole('button', { name: t('tls.isporuciSada') })).toBeDisabled();
	});

	it('bez zahtjeva objašnjava labele', async () => {
		stub([]);
		me(['svc.view', 'svc.deploy']);
		render(TlsTab, { service: 'demo' });
		expect(await screen.findByText(t('tls.prazno'))).toBeInTheDocument();
	});
});
