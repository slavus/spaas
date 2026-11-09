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

describe('preuzet servis', () => {
	it('restart traži potvrdu prije naredbe', async () => {
		const calls: Call[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				const method = init?.method ?? 'GET';
				calls.push({ method, url });
				let body: unknown = {};
				if (url === '/api/services/demo') {
					body = {
						...DETAIL,
						spec: {
							name: 'demo',
							node: 'edge',
							adoption: {
								state: 'unmanaged',
								sourceDir: '/opt/demo',
								project: 'demo_src',
								composeFiles: ['compose.yml'],
								originalPorts: []
							}
						},
						sources: {}
					};
				} else if (url === '/api/services') body = [];
				else if (url.endsWith('/actions/restart')) body = { ok: true, output: '' };
				else if (url.endsWith('/containers'))
					body = [{ name: 'demo-web-1', service: 'web', state: 'running', health: '' }];
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		render(Page);
		expect(await screen.findByText(t('akcije.radi', { n: 1 }))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('akcije.restart') }));
		expect(screen.getByRole('alertdialog')).toHaveTextContent(t('akcije.restartPotvrda', { ime: 'demo' }));
		const restarts = () => calls.filter((c) => c.url.endsWith('/actions/restart'));
		expect(restarts()).toHaveLength(0);
		await fireEvent.click(screen.getByRole('button', { name: t('akcije.restartDa') }));
		await waitFor(() => expect(restarts()).toHaveLength(1));
	});
});

describe('preuzet servis u usklađivanju', () => {
	it('bez posla nudi vraćanje tek nakon potvrde', async () => {
		const calls: Call[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				const method = init?.method ?? 'GET';
				calls.push({ method, url });
				let body: unknown = {};
				if (url === '/api/services/demo') {
					body = {
						...DETAIL,
						spec: {
							name: 'demo',
							node: 'edge',
							adoption: {
								state: 'converting',
								sourceDir: '/opt/demo',
								project: 'demo_src',
								composeFiles: ['compose.yml'],
								originalPorts: []
							}
						},
						sources: { 'compose.yml': 'services: {}\n' }
					};
				} else if (url === '/api/services') body = [];
				else if (url === '/api/adopt/convert/abort') body = { jobId: 'j9' };
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		render(Page);
		expect(await screen.findByText(t('preuzet.uTijeku'))).toBeInTheDocument();
		expect(screen.getByRole('tab', { name: t('preuzet.karticaIzvorne') })).toBeInTheDocument();
		expect(screen.queryByRole('tab', { name: t('servis.karticaCompose') })).toBeNull();
		for (const label of ['akcije.restart', 'akcije.stop', 'akcije.start', 'preuzet.uskladi']) {
			expect(screen.queryByRole('button', { name: t(label) })).toBeNull();
		}

		await fireEvent.click(screen.getByRole('button', { name: t('preuzet.vrati') }));
		expect(screen.getByRole('alertdialog')).toHaveTextContent(t('preuzet.vratiPotvrda', { ime: 'demo' }));
		expect(calls.some((c) => c.url === '/api/adopt/convert/abort')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('preuzet.vratiDa') }));
		await waitFor(() =>
			expect(calls.some((c) => c.method === 'POST' && c.url === '/api/adopt/convert/abort')).toBe(true)
		);
	});
});
