import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/history'), params: {} } }));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string };

function stubApi(calls: Call[]) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url });
			let body: unknown = null;
			if (url.startsWith('/api/history'))
				body = { commits: [], running: [{ jobId: 'job-1', title: 'Backup demo', startedAt: '2026-11-08T10:00:00Z' }] };
			else if (url === '/api/drift')
				body = [
					{
						kind: 'service',
						subject: 'demo',
						node: 'edge',
						detectedAt: '2026-11-08T10:00:00Z',
						diff: '-a\n+b\n',
						files: ['compose.yml'],
						acceptBlocked: null
					}
				];
			else if (url === '/api/status')
				body = { head: 'h', repoError: null, driftError: null, cluster: 'c', baseDomain: 'x', nodes: [] };
			return new Response(body === null ? null : JSON.stringify(body), { status: body === null ? 204 : 200 });
		})
	);
}

const overwrites = (calls: Call[]) => calls.filter((c) => c.method === 'POST' && c.url.endsWith('/overwrite'));

afterEach(() => vi.unstubAllGlobals());

describe('povijest', () => {
	it('Pregazi traži potvrdu; odustajanje ne šalje ništa', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);
		const pregazi = await screen.findByRole('button', { name: t('povijest.pregazi') });

		await fireEvent.click(pregazi);
		const dialog = screen.getByRole('alertdialog');
		expect(dialog).toHaveTextContent(t('povijest.pregaziPotvrda', { servis: 'demo', node: 'edge' }));
		expect(overwrites(calls)).toHaveLength(0);

		await fireEvent.click(screen.getByRole('button', { name: t('potvrda.odustani') }));
		expect(screen.queryByRole('alertdialog')).toBeNull();
		expect(overwrites(calls)).toHaveLength(0);
	});

	it('Pregazi nakon potvrde poziva overwrite', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('povijest.pregazi') }));

		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregaziDa') }));

		await waitFor(() => expect(overwrites(calls)).toHaveLength(1));
		expect(overwrites(calls)[0].url).toBe('/api/drift/service/demo/overwrite');
	});

	it('historyAcceptAsksSameConfirmationsAsBanners: Caddy na čekanju i .env koji nedostaje', async () => {
		const calls: { method: string; url: string; body: unknown }[] = [];
		const caddy = {
			kind: 'caddy',
			subject: 'edge',
			node: 'edge',
			detectedAt: '2026-11-08T10:00:00Z',
			diff: '=== conf/sites/a.caddy ===\n+x\n',
			files: ['conf/sites/a.caddy'],
			acceptBlocked: null
		};
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				const method = init?.method ?? 'GET';
				const body = init?.body ? JSON.parse(String(init.body)) : undefined;
				calls.push({ method, url, body });
				if (url.startsWith('/api/history')) return new Response(JSON.stringify({ commits: [], running: [] }));
				if (url === '/api/drift') return new Response(JSON.stringify([caddy]));
				if (url === '/api/status') return new Response(JSON.stringify({ head: 'h', nodes: [] }));
				if (url.endsWith('/accept')) {
					if (!body?.revertUnapplied) {
						return new Response(
							JSON.stringify({ violations: [{ code: 'CADDY_NOT_APPLIED', message: 'noviji commit' }] }),
							{ status: 422 }
						);
					}
					return new Response(JSON.stringify({ commit: 'abcdef1234' }));
				}
				return new Response(null, { status: 204 });
			})
		);
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('povijest.prihvati') }));
		const dialog = await screen.findByRole('alertdialog');
		expect(dialog).toHaveTextContent(t('driftBanner.caddyPonisti', { edge: 'edge' }));
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.caddyPonistiDa') }));
		await waitFor(() =>
			expect(calls.some((c) => c.url.endsWith('/accept') && (c.body as { revertUnapplied?: boolean })?.revertUnapplied)).toBe(
				true
			)
		);
		expect(screen.queryByText('noviji commit')).toBeNull();
	});

	it('posao u tijeku vodi na stranicu posla', async () => {
		stubApi([]);
		render(Page);
		const link = await screen.findByRole('link', { name: /Backup demo/ });
		expect(link).toHaveAttribute('href', '/jobs/job-1');
	});
});
