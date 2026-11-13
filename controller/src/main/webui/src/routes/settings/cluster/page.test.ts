import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { VIEW } from '#lib/settings/clusterFixture.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({
	page: { url: new URL('http://localhost/settings/cluster'), params: {} }
}));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string; body: unknown };
let calls: Call[] = [];

beforeEach(() => {
	calls = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			calls.push({
				method,
				url,
				body: init.body ? JSON.parse(String(init.body)) : null
			});
			if (url === '/api/cluster/settings' && method === 'GET')
				return new Response(JSON.stringify(VIEW), { status: 200 });
			if (url === '/api/cluster/settings' && method === 'PUT')
				return new Response(
					JSON.stringify({
						commit: 'def4567890',
						warnings: [{ code: 'SERVICES_ON_OLD_BASE', message: 'x', count: 2 }],
						applyError: null,
						notes: []
					}),
					{ status: 200 }
				);
			if (url === '/api/cluster/git-remote/probe')
				return new Response(
					JSON.stringify({
						hostKey: 'ssh-ed25519 AAAA',
						fingerprint: 'SHA256:otisak',
						reachable: true,
						empty: true,
						containsHead: false,
						behind: false,
						error: null
					}),
					{ status: 200 }
				);
			if (url === '/api/cluster/git-remote') return new Response(JSON.stringify({ restart: true }), { status: 202 });
			return new Response('{}', { status: 200 });
		})
	);
});

afterEach(() => vi.unstubAllGlobals());

describe('Postavke → Klaster', () => {
	it('formRoundTrip: domena, e-mail i jezik idu u jedan PUT s HEAD-om; upozorenje se prikazuje', async () => {
		render(Page);
		const base = await screen.findByLabelText(new RegExp(t('klaster.baznaDomena')));
		expect(base).toHaveValue('apps.example.com');
		await fireEvent.input(base, { target: { value: 'novi.example.com' } });
		expect(screen.getByText(t('klaster.domenaUpozorenje', { domena: 'apps.example.com' }))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('klaster.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(calls.find((c) => c.method === 'PUT')?.body).toEqual({
			expectedHead: 'abc1234',
			baseDomain: 'novi.example.com',
			acmeEmail: 'ops@example.com',
			defaultLanguage: 'hr'
		});
		// na hrvatskom ide poruka poslužitelja (codeText je null), uz broj servisa
		expect(await screen.findByText('x (2)')).toBeInTheDocument();
	});

	it('dnsShowsSetNotValue: oznaka „postavljeno“, polje prazno i lozinkom skriveno', async () => {
		render(Page);
		const input = await screen.findByLabelText(/DNS_API_TOKEN/);
		expect(input).toHaveValue('');
		expect(input).toHaveAttribute('type', 'password');
		expect(screen.getByTestId('dns-set-DNS_API_TOKEN')).toHaveTextContent(t('klaster.postavljeno'));
		// cloudflare traži noviji Caddy: spremanje onemogućeno uz poveznicu na nadogradnju
		await fireEvent.click(screen.getByLabelText('cloudflare'));
		expect(screen.getByText(t('klaster.dnsCaddyNadogradnja'))).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('klaster.dnsSpremi') })).toBeDisabled();
	});

	it('runtimeOthersDisabled: Docker odabran, Podman i k3s onemogućeni', async () => {
		render(Page);
		await screen.findByText(t('klaster.runtimePod'));
		expect(screen.getByLabelText(/Docker/)).toBeChecked();
		expect(screen.getByLabelText(/Podman/)).toBeDisabled();
		expect(screen.getByLabelText(/k3s/)).toBeDisabled();
		expect(screen.getByText('28.1.1')).toBeInTheDocument();
	});

	it('gitChangeNeedsFingerprintConfirm: promjena tek nakon provjere i potvrde otiska', async () => {
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('klaster.gitPromjena') }));
		await fireEvent.input(screen.getByLabelText(new RegExp(t('klaster.gitNoviUrl'))), {
			target: { value: 'ssh://git@novi.example.com/klaster.git' }
		});
		const change = screen.getByRole('button', {
			name: t('klaster.gitPromijeni')
		});
		expect(change).toBeDisabled();
		await fireEvent.click(screen.getByRole('button', { name: t('klaster.gitProvjeri') }));
		expect(await screen.findByTestId('git-fingerprint')).toHaveTextContent('SHA256:otisak');
		expect(change).toBeDisabled();
		await fireEvent.click(screen.getByLabelText(t('klaster.gitOtisakPotvrdi')));
		expect(change).not.toBeDisabled();
		await fireEvent.click(change);
		await waitFor(() => expect(calls.some((c) => c.url === '/api/cluster/git-remote')).toBe(true));
		expect(calls.find((c) => c.url === '/api/cluster/git-remote')?.body).toEqual({
			url: 'ssh://git@novi.example.com/klaster.git',
			hostKey: 'ssh-ed25519 AAAA',
			expectedHead: 'abc1234'
		});
		expect(await screen.findByText(t('klaster.gitRestart'))).toBeInTheDocument();
	});
});
