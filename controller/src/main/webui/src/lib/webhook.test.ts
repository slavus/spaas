import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/git'), params: {} } }));

const { webhookUrl, deliveryLabel } = await import('./webhook');
const { session } = await import('./session.svelte');
const { default: Page } = await import('../routes/settings/git/+page.svelte');

type Call = { method: string; url: string };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(route: (method: string, url: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url });
			return route(method, url) ?? json({});
		})
	);
	return calls;
}

const off = { enabled: false, error: null, lastAccepted: null, lastRejected: null };

beforeEach(() => {
	session.status = null;
});

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('webhook', () => {
	it('URL webhooka je na hostu spaas.<bazna>, bez bazne domene na adresi GUI-ja', () => {
		expect(webhookUrl('apps.example.hr', 'http://localhost:5173')).toBe(
			'https://spaas.apps.example.hr/api/webhook/git'
		);
		expect(webhookUrl(null, 'https://spaas.example.hr/')).toBe('https://spaas.example.hr/api/webhook/git');
		expect(webhookUrl('  ', 'https://x.hr')).toBe('https://x.hr/api/webhook/git');
	});

	it('ishod isporuke na hrvatskom', () => {
		for (const r of ['accepted', 'coalesced', 'rejected']) {
			expect(deliveryLabel(r)).toBe(t(`webhook.ishod.${r}`));
			expect(t(`webhook.ishod.${r}`)).not.toBe(`webhook.ishod.${r}`);
		}
		expect(deliveryLabel('nesto')).toBe('nesto');
	});

	it('isključen webhook: URL iz bazne domene, bez isporuka, gumb za tajnu', async () => {
		session.status = {
			head: null,
			repoError: null,
			driftError: null,
			cluster: 'c',
			baseDomain: 'apps.example.hr',
			nodes: []
		};
		stub((m, u) => (m === 'GET' && u === '/api/webhook' ? json(off) : undefined));
		render(Page);
		expect(await screen.findByText(t('webhook.iskljucen'))).toBeTruthy();
		expect(screen.getByText('https://spaas.apps.example.hr/api/webhook/git')).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.generiraj') })).toBeTruthy();
		expect(screen.queryByRole('button', { name: t('webhook.iskljuci') })).toBeNull();
		expect(screen.getAllByText(t('webhook.nikad'))).toHaveLength(2);
	});

	it('nova tajna se prikazuje jednom; prihvaćena i odbijena isporuka posebno', async () => {
		let enabled = false;
		const calls = stub((m, u) => {
			if (m === 'GET' && u === '/api/webhook')
				return json({
					enabled,
					error: null,
					lastAccepted: enabled ? { at: '2026-11-10T10:00:00Z', result: 'accepted' } : null,
					lastRejected: enabled ? { at: '2026-11-10T10:05:00Z', result: 'rejected' } : null
				});
			if (m === 'POST' && u === '/api/webhook/secret') {
				enabled = true;
				return json({ secret: 'Abc123Abc123Abc123Abc123Abc123Ab', commit: 'deadbeefcafe' });
			}
			return undefined;
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('webhook.generiraj') }));
		expect(await screen.findByText('Abc123Abc123Abc123Abc123Abc123Ab')).toBeTruthy();
		expect(screen.getByText(t('webhook.jednom'))).toBeTruthy();
		expect(calls.some((c) => c.method === 'POST' && c.url === '/api/webhook/secret')).toBe(true);
		await waitFor(() => expect(screen.getByText(t('webhook.ukljucen'))).toBeTruthy());
		expect(screen.getByText(t('webhook.ishod.accepted'), { exact: false })).toBeTruthy();
		expect(screen.getByText(t('webhook.ishod.rejected'), { exact: false })).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.zamijeni') })).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.iskljuci') })).toBeTruthy();
	});

	it('oneFeedbackPerSite: spremanje i kopiranje javlja samo toast, bez poruke na stranici', async () => {
		const { toasts, clearToasts } = await import('./toast.svelte');
		clearToasts();
		vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText: vi.fn(async () => {}) } });
		stub((m, u) => {
			if (m === 'GET' && u === '/api/webhook') return json(off);
			if (m === 'POST' && u === '/api/webhook/secret')
				return json({ secret: 'Abc123Abc123Abc123Abc123Abc123Ab', commit: 'deadbeefcafe' });
			return undefined;
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('webhook.generiraj') }));
		const saved = t('webhook.spremljeno', { commit: 'deadbee' });
		await waitFor(() => expect(toasts.list.map((x) => x.title)).toContain(saved));
		expect(screen.queryByText(saved)).toBeNull();
		await fireEvent.click(screen.getAllByRole('button', { name: t('webhook.kopiraj') })[0]);
		await waitFor(() => expect(toasts.list.map((x) => x.title)).toContain(t('toast.kopirano')));
		expect(screen.queryByText(t('webhook.kopirano'))).toBeNull();
		clearToasts();
	});

	it('tajna koja se ne može dešifrirati: greška, a zamjena i isključivanje ostaju', async () => {
		stub((m, u) =>
			m === 'GET' && u === '/api/webhook'
				? json({ ...off, enabled: true, error: 'tajna se ne može dešifrirati' })
				: undefined
		);
		render(Page);
		expect(await screen.findByText('tajna se ne može dešifrirati', { exact: false })).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.zamijeni') })).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.iskljuci') })).toBeTruthy();
	});
});
