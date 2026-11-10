import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { day } from '#lib/format.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));

const { default: DeletedServices } = await import('./DeletedServices.svelte');

type Call = { method: string; url: string; body: unknown };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(route: (method: string, url: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			return route(method, url) ?? json({});
		})
	);
	return calls;
}

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

const rows = [
	{
		service: 'stari',
		node: 'n2',
		repository: 's3:https://s3.example/b/spaas/stari',
		finalTs: '2026-10-16T10:00:00Z',
		keepUntil: '2026-11-15',
		purgeable: true
	},
	{
		service: 'novi',
		node: 'n2',
		repository: null,
		finalTs: '2026-11-08T10:00:00Z',
		keepUntil: '2026-12-08',
		purgeable: false
	}
];

describe('DeletedServices', () => {
	it('prikazuje čuvanje i trajno briše tek uz upisano ime (i posebnu potvrdu za podatke)', async () => {
		const calls = stub((method, url) => {
			if (url === '/api/backups/deleted') return json(rows);
			if (method === 'POST') return json({ jobId: 'p1' });
			return undefined;
		});
		render(DeletedServices);

		expect(await screen.findByText(t('obrisani.spremno'))).toBeInTheDocument();
		expect(screen.getByText(t('obrisani.cuvaSeDo', { datum: day('2026-12-08') }))).toBeInTheDocument();
		const buttons = screen.getAllByRole('button', { name: t('obrisani.trajnoObrisi') });
		expect(buttons).toHaveLength(1);
		await fireEvent.click(buttons[0]);

		const go = screen.getByRole('button', { name: t('obrisani.potvrdi') }) as HTMLButtonElement;
		expect(go.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText(t('obrisani.potvrdaPolje')), { target: { value: 'stari' } });
		expect(go.disabled).toBe(false);
		await fireEvent.click(screen.getByLabelText(t('obrisani.iPodaci', { ime: 'stari' })));
		expect(go.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText(t('obrisani.potvrdaPodaci')), { target: { value: 'stari' } });
		expect(go.disabled).toBe(false);
		await fireEvent.click(go);

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/p1'));
		const post = calls.find((c) => c.method === 'POST');
		expect(post?.url).toBe('/api/backups/deleted/stari/purge');
		expect(post?.body).toEqual({ confirmName: 'stari', includeData: true, confirmData: 'stari' });
	});

	it('bez obrisanih servisa ne prikazuje ništa', async () => {
		const calls = stub((_m, url) => (url === '/api/backups/deleted' ? json([]) : undefined));
		const { container } = render(DeletedServices);
		await waitFor(() => expect(calls).toHaveLength(1));
		expect(container.textContent?.trim()).toBe('');
	});
});
