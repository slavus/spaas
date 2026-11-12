import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string; body: unknown };

const EDGE_ONLY = [{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [], memAvailableMb: 3000 }];

const TEMPLATES = [
	{
		id: 'gitea',
		name: 'Gitea',
		description: 'Git hosting',
		minMemoryMb: 1280,
		exposed: true,
		containers: [
			{ name: 'gitea', image: 'gitea/gitea:28.3.0', backup: 'files' },
			{ name: 'db', image: 'postgres:17.11', backup: 'postgres' }
		],
		builtin: false,
		inRepo: true,
		error: null,
		catalog: 'main',
		version: '1',
		status: 'draft',
		requiresDomain: true,
		backupHooks: ['pre: docker compose exec -T gitea gitea dump']
	},
	{
		id: 'openldap',
		name: 'OpenLDAP',
		description: 'Imenik',
		minMemoryMb: 128,
		exposed: false,
		containers: [{ name: 'ldap', image: 'vegardit/openldap:2.6.10', backup: 'files' }],
		builtin: true,
		inRepo: false,
		error: null,
		catalog: null,
		version: null,
		status: null,
		requiresDomain: false
	}
];

const PREVIEW = {
	compose: 'services:\n  gitea: {}\n',
	envKeys: [{ key: 'GITEA_ADMIN_PASSWORD', secret: true }],
	caddyDiff: '@@ -1 +1,2 @@\n+git.test.local {\n',
	backupSteps: ['dump: pg_dump db'],
	installSteps: ['mkdir -p /services/git', 'docker compose pull'],
	warnings: [{ code: 'TEMPLATE_DRAFT', message: 'Predložak gitea je nacrt', blocking: true }]
};

const CREATED = {
	commit: 'abc1234def',
	applied: true,
	applyError: null,
	warnings: [],
	credentials: [{ key: 'GITEA_ADMIN_PASSWORD', value: 'Lozinka1234567890abcdefghijklmno', secret: true }],
	notes: 'Administrator je admin.',
	firstRunWarning: true,
	domain: 'git.test.local',
	steps: [],
	jobId: 'j1'
};

const FOLLOW_UP = {
	id: 'j1',
	title: 'Dovršetak instalacije git',
	status: 'running',
	steps: [
		{ name: 'HTTPS', status: 'ok', detail: 'https://git.test.local: 200' },
		{ name: 'postInstall', status: 'running', detail: '' }
	],
	log: '',
	startedAt: '2026-11-10T10:00:00Z',
	finishedAt: null
};

/** GET /api/templates/gitea: zadano odmah; test utrke ga odgađa */
let giteaDetail: () => Promise<unknown> = async () => ({
	id: 'gitea',
	name: 'Gitea',
	expose: { container: 'gitea', port: 3000 },
	notes: null
});

/** POST /api/services: odgovor (zadano CREATED) ili greška mreže */
let createResponse: () => Response | Promise<Response> = () => new Response(JSON.stringify(CREATED), { status: 200 });

function stubApi(
	calls: Call[],
	nodes: unknown[] = EDGE_ONLY,
	allowServicesOnEdge = true,
	services: { name: string }[] = []
) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : null });
			let body: unknown = {};
			if (url === '/api/status') {
				body = {
					head: 'h1',
					repoError: null,
					driftError: null,
					cluster: 'c',
					baseDomain: 'test.local',
					nodes: (nodes as { name: string }[]).map((n) => n.name),
					edgeNode: 'edge',
					allowServicesOnEdge
				};
			} else if (url === '/api/nodes') {
				body = nodes;
			} else if (url === '/api/services' && method === 'GET') {
				body = services;
			} else if (url === '/api/templates') {
				body = TEMPLATES;
			} else if (url === '/api/templates/gitea') {
				body = await giteaDetail();
			} else if (url === '/api/templates/openldap') {
				body = { id: 'openldap', name: 'OpenLDAP', expose: null, notes: null, firstRunWarning: false };
			} else if (url === '/api/import') {
				body = { compose: 'services: {}\n', env: [], exposedContainer: null, exposedPort: null, notes: [] };
			} else if (url === '/api/services/preview') {
				const req = JSON.parse(String(init.body)) as { template: string | null };
				body = req.template === 'gitea' ? PREVIEW : { ...PREVIEW, warnings: [] };
			} else if (url === '/api/services' && method === 'POST') {
				return createResponse();
			} else if (url === '/api/jobs/j1') {
				body = FOLLOW_UP;
			} else if (url === '/api/services/git/initial-credentials') {
				body = { credentials: CREATED.credentials };
			}
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

afterEach(() => {
	vi.unstubAllGlobals();
	// stanje sesije je zajedničko modulu: svaki test učitava svoje
	session.status = null;
	createResponse = () => new Response(JSON.stringify(CREATED), { status: 200 });
	giteaDetail = async () => ({ id: 'gitea', name: 'Gitea', expose: { container: 'gitea', port: 3000 }, notes: null });
});

const next = () => screen.getByRole('button', { name: t('novi.dalje') });

async function chooseCustomCompose() {
	await waitFor(() => expect(screen.getByText(t('novi.vlastiti'))).toBeInTheDocument());
	await fireEvent.click(screen.getByText(t('novi.vlastiti')));
	await fireEvent.input(screen.getByLabelText(t('novi.compose')), { target: { value: 'services: {}' } });
	await fireEvent.click(screen.getByText(t('novi.pregledaj')));
	await waitFor(() => expect(next()).not.toBeDisabled());
	await fireEvent.click(next());
}

async function typeName(name: string) {
	await fireEvent.input(screen.getByLabelText(new RegExp(t('novi.ime'))), { target: { value: name } });
}

describe('novi servis', () => {
	it('čarobnjak šalje create na POST /api/services i pregled za izabrani node', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);

		await chooseCustomCompose();
		await typeName('demo');
		await fireEvent.click(next());
		await fireEvent.click(next());
		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeTruthy());
		await fireEvent.click(screen.getByText(t('novi.stvori')));

		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/services')).toBe(true));
		const post = calls.find((c) => c.method === 'POST' && c.url === '/api/services')!;
		expect(post.body).toMatchObject({ name: 'demo', node: 'edge', template: null, compose: 'services: {}\n',
			expose: null, apply: true, expectedHead: 'h1' });
		// pregled se radi za izabrani node; ništa se ne commita
		const preview = calls.find((c) => c.url === '/api/services/preview')!;
		expect(preview.body).toMatchObject({ name: 'demo', node: 'edge', domain: null });
		expect(calls.filter((c) => c.method === 'PUT')).toHaveLength(0);
	});

	it('wizardTeamLabel: tim iz koraka Osnovno ide u pregled i stvaranje, postojeći timovi su ponuđeni', async () => {
		const calls: Call[] = [];
		stubApi(calls, EDGE_ONLY, true, [{ name: 'stari', labels: { tim: 'office' } } as { name: string }]);
		render(Page);

		await chooseCustomCompose();
		await typeName('demo');
		const team = screen.getByLabelText(new RegExp(t('novi.tim'))) as HTMLInputElement;
		await waitFor(() => expect(document.querySelector('#timovi option[value="office"]')).not.toBeNull());
		await fireEvent.input(team, { target: { value: ' web ' } });
		await fireEvent.click(next());
		await fireEvent.click(next());
		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeTruthy());
		expect(calls.find((c) => c.url === '/api/services/preview')!.body).toMatchObject({ team: 'web' });
		await fireEvent.click(screen.getByText(t('novi.stvori')));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/services')).toBe(true));
		expect(calls.find((c) => c.method === 'POST' && c.url === '/api/services')!.body).toMatchObject({
			name: 'demo',
			team: 'web'
		});
	});

	it('wizardTeamFromCreateTeams: bez svc.create na klasteru izbor samo timova iz dodjela, prvi unaprijed izabran', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		session.me = {
			...session.me!,
			cluster: [],
			anyService: ['svc.view', 'svc.create'],
			createTeams: ['office', 'web']
		};
		render(Page);
		await chooseCustomCompose();
		await typeName('demo');
		const team = screen.getByLabelText(new RegExp(t('novi.tim'))) as HTMLSelectElement;
		expect(team.tagName).toBe('SELECT');
		expect([...team.options].map((o) => o.value)).toEqual(['office', 'web']);
		await waitFor(() => expect(team.value).toBe('office'));
		await fireEvent.change(team, { target: { value: 'web' } });
		await fireEvent.click(next());
		await fireEvent.click(next());
		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeTruthy());
		await fireEvent.click(screen.getByText(t('novi.stvori')));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/services')).toBe(true));
		expect(calls.find((c) => c.method === 'POST' && c.url === '/api/services')!.body).toMatchObject({ team: 'web' });
	});

	it('duplicateNameCheckedBeforeSubmit', async () => {
		const calls: Call[] = [];
		stubApi(calls, EDGE_ONLY, true, [{ name: 'demo' }]);
		render(Page);

		await chooseCustomCompose();
		await waitFor(() => expect(calls.some((c) => c.url === '/api/services' && c.method === 'GET')).toBe(true));
		await typeName('demo');
		expect(await screen.findByText(t('novi.imeZauzeto'))).toBeInTheDocument();
		expect(next()).toBeDisabled();

		await typeName('Demo!');
		expect(screen.getByText(t('novi.imeNeispravno'))).toBeInTheDocument();
		expect(next()).toBeDisabled();

		await typeName('demo-2');
		expect(screen.queryByText(t('novi.imeZauzeto'))).toBeNull();
		expect(next()).not.toBeDisabled();
		// ništa nije poslano prije potvrde
		expect(calls.some((c) => c.url === '/api/services/preview' || c.method === 'POST' && c.url === '/api/services'))
			.toBe(false);
	});

	it('smještaj: preporuka je node s najviše slobodnog RAM-a, edge nije ponuđen', async () => {
		const calls: Call[] = [];
		stubApi(
			calls,
			[
				{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [], memAvailableMb: 30000 },
				{ name: 'n1', address: '10.0.0.2', edge: false, basePath: null, services: [], memAvailableMb: 4096 },
				{ name: 'n2', address: '10.0.0.3', edge: false, basePath: null, services: [], memAvailableMb: 12288 }
			],
			false
		);
		render(Page);

		await chooseCustomCompose();
		await typeName('demo');
		await fireEvent.click(next());

		const select = screen.getByLabelText(t('novi.node')) as HTMLSelectElement;
		expect(select.value).toBe('n2');
		expect([...select.options].map((o) => o.value)).toEqual(['n2', 'n1']);
		expect(select.options[0].textContent).toContain(t('smjestaj.preporuka'));
		expect(screen.getByText(t('smjestaj.edgeIskljucen', { edge: 'edge' }))).toBeInTheDocument();
	});

	it('predložak: nacrt traži „koristi nacrt“, a lozinka admina i upozorenje instalatera prikazuju se jednom', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);

		await waitFor(() => expect(screen.getByText('Gitea')).toBeInTheDocument());
		expect(screen.getByText(t('katalog.uPripremi'))).toBeInTheDocument();
		await fireEvent.click(screen.getByText('Gitea'));
		await fireEvent.click(next());
		// ime i poddomena predloženi iz predloška, izlaganje uključeno
		expect((screen.getByLabelText(new RegExp(t('novi.ime'))) as HTMLInputElement).value).toBe('gitea');
		expect(screen.getByLabelText(new RegExp(t('novi.izlozi')))).toBeChecked();
		// predložak koristi ${domain}: bez domene se ne može stvoriti, pa se „Izloži“ ne može isključiti
		expect(screen.getByLabelText(new RegExp(t('novi.izlozi')))).toBeDisabled();
		expect(screen.getByText(t('novi.izloziObavezno'))).toBeInTheDocument();
		await typeName('git');
		await fireEvent.input(screen.getByLabelText(new RegExp(t('novi.poddomena'))), { target: { value: 'git' } });
		await fireEvent.click(next());
		await fireEvent.click(next());

		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeInTheDocument());
		expect(calls.find((c) => c.url === '/api/services/preview')!.body).toMatchObject({
			template: 'gitea',
			name: 'git',
			domain: 'git.test.local',
			expose: { container: 'gitea', port: 3000 }
		});
		expect(screen.getByText('GITEA_ADMIN_PASSWORD')).toBeInTheDocument();
		expect(screen.getByText(/Predložak gitea je nacrt/)).toBeInTheDocument();
		const create = screen.getByText(t('novi.stvori')).closest('button')!;
		expect(create).toBeDisabled();
		await fireEvent.click(screen.getByLabelText(new RegExp(t('katalog.koristiNacrt'))));
		expect(create).not.toBeDisabled();
		await fireEvent.click(create);

		await waitFor(() => expect(screen.getByText('Lozinka1234567890abcdefghijklmno')).toBeInTheDocument());
		expect(calls.find((c) => c.method === 'POST' && c.url === '/api/services')!.body).toMatchObject({
			template: 'gitea',
			allowDraft: true
		});
		expect(screen.getByText(t('novi.lozinkaJednom'))).toBeInTheDocument();
		expect(screen.getByText(t('novi.predlozakInstalaterJavan', { domena: 'git.test.local' }))).toBeInTheDocument();
		expect(screen.getByText('Administrator je admin.')).toBeInTheDocument();
		// HTTPS, postInstall i prvi backup: jedan posao koji ekran rezultata prati
		expect(screen.getByRole('link', { name: t('novi.posaoNakon') })).toHaveAttribute('href', '/jobs/j1');
		await waitFor(() => expect(screen.getByText('https://git.test.local: 200')).toBeInTheDocument());
		expect(screen.getByText('postInstall')).toBeInTheDocument();
	});

	it('izgubljen odgovor na stvaranje: lozinke se preuzimaju još jednom', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		createResponse = () => Promise.reject(new TypeError('Failed to fetch'));
		render(Page);

		await waitFor(() => expect(screen.getByText('OpenLDAP')).toBeInTheDocument());
		await fireEvent.click(screen.getByText('OpenLDAP'));
		await fireEvent.click(next());
		await typeName('git');
		await fireEvent.click(next());
		await fireEvent.click(next());
		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeInTheDocument());
		await fireEvent.click(screen.getByText(t('novi.stvori')).closest('button')!);

		const recover = await screen.findByRole('button', { name: t('novi.preuzmiLozinke') });
		await fireEvent.click(recover);
		await waitFor(() => expect(screen.getByText('Lozinka1234567890abcdefghijklmno')).toBeInTheDocument());
		expect(calls.some((c) => c.url === '/api/services/git/initial-credentials')).toBe(true);
	});

	it('vlastita domena: upozorenje za DNS u koraku Osnovno', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);

		await waitFor(() => expect(screen.getByText('Gitea')).toBeInTheDocument());
		await fireEvent.click(screen.getByText('Gitea'));
		await fireEvent.click(next());
		await fireEvent.input(screen.getByLabelText(new RegExp(t('novi.poddomena'))), {
			target: { value: 'git.example.org' }
		});
		await waitFor(() => expect(calls.some((c) => c.url === '/api/dns/check?domain=git.example.org')).toBe(true), {
			timeout: 2000
		});
	});

	it('backup hookovi predloška prikazani su kao naredbe koje se izvode kao root na nodeu', async () => {
		stubApi([]);
		render(Page);
		await waitFor(() => expect(screen.getByText('Gitea')).toBeInTheDocument());
		await fireEvent.click(screen.getByText('Gitea'));
		await fireEvent.click(next());
		const hooks = screen.getByTestId('template-hooks');
		expect(hooks).toHaveTextContent(t('novi.hookovi'));
		expect(hooks).toHaveTextContent('pre: docker compose exec -T gitea gitea dump');
	});

	it('kasni odgovor prethodno izabranog predloška ne prepisuje novi izbor', async () => {
		let release: () => void = () => {};
		giteaDetail = () =>
			new Promise((r) => {
				release = () =>
					r({ id: 'gitea', name: 'Gitea', expose: { container: 'gitea', port: 3000 }, notes: null, firstRunWarning: true });
			});
		stubApi([]);
		render(Page);
		await waitFor(() => expect(screen.getByText('Gitea')).toBeInTheDocument());
		await fireEvent.click(screen.getByText('Gitea'));
		await fireEvent.click(screen.getByText('OpenLDAP'));
		await waitFor(() => expect(next()).not.toBeDisabled());
		release();
		await new Promise((r) => setTimeout(r, 0));
		await fireEvent.click(next());
		await typeName('ldap');
		expect(screen.queryByText(t('novi.predlozakInstalaterJavan', { domena: '…' }), { exact: false })).toBeNull();
		expect(screen.queryByTestId('template-hooks')).toBeNull();
		expect(screen.getByLabelText(new RegExp(t('novi.izlozi')))).toBeDisabled();
	});

	it('zauzet servis ili node (409): bez ponovnog učitavanja i bez preuzimanja lozinki', async () => {
		stubApi([]);
		createResponse = () =>
			new Response(JSON.stringify({ code: 'SERVICE_BUSY', error: 'Servis git je zauzet: trajno brisanje backupa git' }), {
				status: 409
			});
		render(Page);
		await waitFor(() => expect(screen.getByText('OpenLDAP')).toBeInTheDocument());
		await fireEvent.click(screen.getByText('OpenLDAP'));
		await fireEvent.click(next());
		await typeName('git');
		await fireEvent.click(next());
		await fireEvent.click(next());
		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeInTheDocument());
		await fireEvent.click(screen.getByText(t('novi.stvori')).closest('button')!);

		expect(await screen.findByText(/trajno brisanje backupa git/)).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('servis.ucitajNovo') })).toBeNull();
		expect(screen.queryByRole('button', { name: t('novi.preuzmiLozinke') })).toBeNull();
	});
});
