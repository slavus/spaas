import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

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

describe('servis prema pravima', () => {
	const RICH = {
		spec: { name: 'demo', node: 'edge', domain: 'demo.test.local', expose: { container: 'web', port: 80 } },
		compose: 'services: {}\n',
		env: [{ key: 'A', value: '1', secret: false }],
		head: 'h1'
	};

	function stubRich(calls: Call[] = []) {
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				const method = init?.method ?? 'GET';
				calls.push({ method, url });
				let body: unknown = {};
				if (url === '/api/services/demo') body = RICH;
				else if (url === '/api/services')
					body = [{ name: 'demo', node: 'edge', domain: 'demo.test.local', state: 'ok', containers: [{ name: 'web', image: 'nginx', backup: 'files' }] }];
				else if (url.endsWith('/containers')) body = [{ name: 'demo-web-1', service: 'web', state: 'running', health: '' }];
				else if (url.endsWith('/env-history')) body = {};
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		return calls;
	}

	function asUser(perms: string[], over: Partial<NonNullable<typeof session.me>> = {}) {
		session.me = {
			username: 'ana',
			displayName: null,
			source: 'local',
			mfa: true,
			viewAs: null,
			cluster: [],
			services: { demo: ['svc.view', ...perms] },
			anyService: ['svc.view', ...perms],
			rbacInvalid: null,
			...over
		};
	}

	it('envReadOnlyWithoutEnvPerm', async () => {
		stubRich();
		asUser(['svc.deploy', 'svc.control']);
		render(Page);
		await fireEvent.click(await screen.findByRole('tab', { name: t('servis.karticaEnv') }));

		expect(await screen.findByText(t('pravo.nemas', { opis: t('pravo.opis.svc.env') }), { exact: false })).toBeInTheDocument();
		expect(screen.getByRole('textbox', { name: 'A' })).toBeDisabled();
		expect(screen.queryByRole('button', { name: t('servis.spremi') })).toBeNull();
		// compose je i dalje urediv (svc.deploy)
		await fireEvent.click(screen.getByRole('tab', { name: t('servis.karticaCompose') }));
		expect(screen.getByRole('textbox', { name: 'compose.yml' })).not.toHaveAttribute('readonly');
		expect(screen.getByRole('button', { name: t('servis.spremi') })).toBeInTheDocument();
	});

	it('compose i postavke bez svc.deploy su samo za čitanje', async () => {
		stubRich();
		asUser(['svc.env']);
		render(Page);
		await fireEvent.click(await screen.findByRole('tab', { name: t('servis.karticaCompose') }));
		expect(screen.getByRole('textbox', { name: 'compose.yml' })).toHaveAttribute('readonly');
		expect(screen.queryByRole('button', { name: t('servis.spremi') })).toBeNull();
		expect(screen.getByText(t('pravo.nemas', { opis: t('pravo.opis.svc.deploy') }), { exact: false })).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('tab', { name: t('servisPostavke.kartica') }));
		expect(await screen.findByRole('textbox', { name: t('servisPostavke.domena') })).toBeDisabled();
		expect(screen.queryByRole('button', { name: t('servisPostavke.spremi') })).toBeNull();
	});

	it('denyShownInsteadOfDelete', async () => {
		const calls = stubRich();
		asUser(['svc.deploy']);
		render(Page);
		await fireEvent.click(await screen.findByRole('tab', { name: t('servisPostavke.kartica') }));

		expect(await screen.findByText(t('pravo.nemas', { opis: t('pravo.opis.svc.delete') }), { exact: false })).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('servisBrisanje.obrisi') })).toBeNull();
		// premještanje traži node.manage: bez pregleda premještanja (kontroler bi dao 403)
		expect(screen.getByText(t('pravo.nemas', { opis: t('pravo.opis.node.manage') }), { exact: false })).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('servisPremjestanje.premjesti') })).toBeNull();
		expect(calls.some((c) => c.url === '/api/services/demo/move' || c.url === '/api/nodes')).toBe(false);
		// start, stop i restart traže svc.control, „Backup sada“ svc.backup
		expect(screen.queryByRole('button', { name: t('akcije.restart') })).toBeNull();
		expect(screen.queryByRole('button', { name: t('backup.sada') })).toBeNull();
	});

	it('prikaži kao: gumbi za izmjenu su onemogućeni', async () => {
		stubRich();
		asUser(['svc.control', 'svc.backup', 'svc.deploy', 'svc.env', 'svc.delete'], { viewAs: 'ana', username: 'hrvoje' });
		render(Page);
		await waitFor(() => expect(screen.getByRole('button', { name: t('akcije.restart') })).toBeDisabled());
		expect(screen.getByRole('button', { name: t('akcije.start') })).toBeDisabled();
		expect(screen.getByRole('button', { name: t('backup.sada') })).toBeDisabled();
		await fireEvent.click(screen.getByRole('tab', { name: t('servis.karticaEnv') }));
		expect(screen.getByRole('textbox', { name: 'A' })).toBeDisabled();
		await fireEvent.click(screen.getByRole('tab', { name: t('servisPostavke.kartica') }));
		expect(await screen.findByRole('button', { name: t('servisBrisanje.obrisi') })).toBeDisabled();
	});

	it('403 s kontrolera: poruka iz tijela bez preusmjeravanja', async () => {
		const { goto } = await import('$app/navigation');
		vi.mocked(goto).mockClear();
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				const method = init?.method ?? 'GET';
				if (method === 'PUT')
					return new Response(JSON.stringify({ error: 'Nemaš pravo: compose.yml i postavke, primjena', code: 'FORBIDDEN', perm: 'svc.deploy' }), { status: 403 });
				let body: unknown = {};
				if (url === '/api/services/demo') body = RICH;
				else if (url === '/api/services') body = [];
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		render(Page);
		await fireEvent.click(await screen.findByRole('tab', { name: t('servis.karticaCompose') }));
		await fireEvent.input(document.querySelector('textarea')!, { target: { value: 'services: {x: {}}\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		const alert = await screen.findByRole('alert');
		expect(alert).toHaveTextContent('Nemaš pravo: compose.yml i postavke, primjena');
		expect(alert.textContent).not.toContain(t('greska.opcenito', { poruka: '' }).trim());
		expect(goto).not.toHaveBeenCalled();
	});
});
