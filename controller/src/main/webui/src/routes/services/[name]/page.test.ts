import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/services/demo'), params: { name: 'demo' } } }));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string };

const DETAIL = {
	spec: { name: 'demo', node: 'edge' },
	compose: 'services: {}\n',
	env: [],
	head: 'h1'
};

function stubApi(calls: Call[]) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url });
			if (method === 'PUT') {
				return new Response(JSON.stringify({ error: 'pomaknuto', currentHead: 'h2' }), { status: 409 });
			}
			let body: unknown = {};
			if (url === '/api/services/demo') body = DETAIL;
			else if (url === '/api/services') body = [];
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

const detailLoads = (calls: Call[]) => calls.filter((c) => c.method === 'GET' && c.url === '/api/services/demo');

afterEach(() => vi.unstubAllGlobals());

describe('servis nakon 409', () => {
	it('Učitaj novu verziju traži potvrdu prije zamjene nacrta', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);
		await fireEvent.click(await screen.findByRole('tab', { name: t('servis.karticaCompose') }));
		expect(detailLoads(calls)).toHaveLength(1);
		const editor = document.querySelector('textarea')!;
		await fireEvent.input(editor, { target: { value: 'services: {x: {}}\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		const reload = await screen.findByRole('button', { name: t('servis.ucitajNovo') });

		await fireEvent.click(reload);
		expect(screen.getByRole('alertdialog')).toHaveTextContent(t('servis.ucitajNovoPotvrda'));
		expect(detailLoads(calls)).toHaveLength(1);
		await fireEvent.click(screen.getByRole('button', { name: t('potvrda.odustani') }));
		expect(detailLoads(calls)).toHaveLength(1);
		expect(document.querySelector('textarea')!.value).toBe('services: {x: {}}\n');

		await fireEvent.click(reload);
		await fireEvent.click(screen.getByRole('button', { name: t('servis.ucitajNovoDa') }));
		await waitFor(() => expect(detailLoads(calls)).toHaveLength(2));
	});
});
