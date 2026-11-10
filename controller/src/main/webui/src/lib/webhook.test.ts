import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/git'), params: {} } }));

const { webhookUrl, deliveryLabel } = await import('./webhook');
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

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('webhook', () => {
	it('URL webhooka je na adresi kontrolera', () => {
		expect(webhookUrl('https://spaas.example.hr')).toBe('https://spaas.example.hr/api/webhook/git');
		expect(webhookUrl('https://spaas.example.hr/')).toBe('https://spaas.example.hr/api/webhook/git');
	});

	it('ishod zadnje isporuke na hrvatskom', () => {
		expect(deliveryLabel('accepted')).toBe(t('webhook.ishod.accepted'));
		expect(deliveryLabel('rejected')).toBe(t('webhook.ishod.rejected'));
		expect(deliveryLabel('rateLimited')).toBe(t('webhook.ishod.rateLimited'));
		expect(deliveryLabel('nesto')).toBe('nesto');
		expect(t('webhook.ishod.accepted')).not.toBe('webhook.ishod.accepted');
	});

	it('isključen webhook: URL, bez isporuke, gumb za tajnu', async () => {
		stub((m, u) => (m === 'GET' && u === '/api/webhook' ? json({ enabled: false, lastDelivery: null }) : undefined));
		render(Page);
		expect(await screen.findByText(t('webhook.iskljucen'))).toBeTruthy();
		expect(screen.getByText(webhookUrl(location.origin))).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.generiraj') })).toBeTruthy();
		expect(screen.queryByRole('button', { name: t('webhook.iskljuci') })).toBeNull();
	});

	it('nova tajna se prikazuje jednom, nakon osvježavanja više ne', async () => {
		let enabled = false;
		const calls = stub((m, u) => {
			if (m === 'GET' && u === '/api/webhook')
				return json({
					enabled,
					lastDelivery: enabled ? { at: '2026-11-10T10:00:00Z', result: 'accepted' } : null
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
		// uključen: gumb je zamjena tajne, uz isključivanje
		expect(screen.getByRole('button', { name: t('webhook.zamijeni') })).toBeTruthy();
		expect(screen.getByRole('button', { name: t('webhook.iskljuci') })).toBeTruthy();
	});
});
