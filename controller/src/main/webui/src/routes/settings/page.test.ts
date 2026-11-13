import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: UsersPage } = await import('./users/+page.svelte');
const { default: RolesPage } = await import('./roles/+page.svelte');
const { default: LdapPage } = await import('./ldap/+page.svelte');
const { default: AuditPage } = await import('./audit/+page.svelte');

type Call = { method: string; url: string; body: unknown };
type Handler = (call: Call) => { status?: number; body?: unknown } | undefined;

/** Lažni kontroler: GET po putu (bez upita) iz `data`, ostalo kroz `handler` (zadano 204). */
function stub(data: Record<string, unknown>, handler: Handler = () => undefined) {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			const call = { method, url, body: init?.body ? JSON.parse(String(init.body)) : null };
			calls.push(call);
			const r = handler(call);
			if (r) return new Response(r.body === undefined ? null : JSON.stringify(r.body), { status: r.status ?? 200 });
			if (method !== 'GET') return new Response(null, { status: 204 });
			const path = url.split('?')[0];
			if (!(path in data)) return new Response(JSON.stringify({ error: 'nema' }), { status: 404 });
			return new Response(JSON.stringify(data[path]), { status: 200 });
		})
	);
	return calls;
}

const PERMS = [
	{ id: 'svc.view', group: 'Servisi', label: 'pregled, metrike, stanje' },
	{ id: 'svc.logs', group: 'Servisi', label: 'logovi' },
	{ id: 'node.view', group: 'Infrastruktura', label: 'nodeovi i promet' },
	{ id: 'users.manage', group: 'Klaster', label: 'korisnici, uloge, LDAP' }
];

const RBAC = {
	head: 'h1',
	perms: PERMS,
	roles: [
		{ id: 'admin', name: 'Admin klastera', perms: PERMS.map((p) => p.id), builtin: true, locked: true },
		{ id: 'viewer', name: 'Čitač', perms: ['svc.view', 'svc.logs', 'node.view'], builtin: true, locked: false },
		{ id: 'racunovodstvo', name: 'Računovodstvo', perms: ['svc.view'], builtin: false, locked: false }
	]
};

const USERS = [
	{
		username: 'ana',
		displayName: 'Ana Anić',
		source: 'ldap',
		groups: ['cn=office,ou=groups,dc=x'],
		grants: [{ role: 'viewer', scope: 'label:tim=office', origin: 'LDAP cn=office,ou=groups,dc=x' }],
		mfa: false,
		lastLogin: '2026-11-10T08:00:00Z',
		disabled: false,
		hasSshKey: false
	},
	{
		username: 'tomo',
		displayName: null,
		source: 'local',
		groups: [],
		grants: [],
		mfa: false,
		lastLogin: null,
		disabled: false,
		hasSshKey: false
	},
	{
		username: 'stari',
		displayName: null,
		source: 'local',
		groups: [],
		grants: [{ role: 'viewer', scope: 'cluster', origin: 'izravno' }],
		mfa: true,
		lastLogin: null,
		disabled: true,
		hasSshKey: false
	}
];

const BASE = {
	'/api/users': USERS,
	'/api/rbac': RBAC,
	'/api/services': [{ name: 'wiki', node: 'n1', domain: null, state: 'ok', containers: [], labels: { tim: 'web' } }]
};

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('Postavke → Korisnici', () => {
	it('userWithoutRolesWarned', async () => {
		stub(BASE);
		render(UsersPage);
		const tomo = (await screen.findByText('tomo')).closest('tr')!;
		expect(tomo).toHaveTextContent(t('korisnici.bezUloga'));
		// LDAP korisnik: izvor, grupe i uloga s porijeklom iz grupe
		const ana = screen.getByText('ana').closest('tr')!;
		expect(ana).toHaveTextContent('LDAP');
		expect(ana).toHaveTextContent('Čitač');
		expect(ana).toHaveTextContent('oznaka tim=office');
		expect(ana).toHaveTextContent('(cn=office,ou=groups,dc=x)');
		// onemogućen korisnik je proziran
		expect(screen.getByText('stari').closest('tr')).toHaveClass('off');
	});

	it('novi korisnik: lozinka najmanje 12 znakova, zatim izravne dodjele', async () => {
		const calls = stub(BASE, (c) =>
			c.method === 'POST' && c.url === '/api/users' ? { status: 201, body: {} } : c.method === 'PUT' ? { body: { commit: 'abc1234' } } : undefined
		);
		render(UsersPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('korisnici.dodaj') }));
		const dlg = screen.getByRole('dialog');
		await fireEvent.input(within(dlg).getByLabelText(t('korisnici.korisnik')), { target: { value: 'marko' } });
		await fireEvent.input(within(dlg).getByLabelText(t('korisnici.lozinka')), { target: { value: 'kratka' } });
		// opseg: oznaka tim= iz postojećih vrijednosti (servis wiki ima tim=web)
		const scope = within(dlg).getByLabelText(t('korisnici.opseg')) as HTMLSelectElement;
		await waitFor(() => expect([...scope.options].map((o) => o.value)).toContain('label:tim=web'));
		await fireEvent.change(within(dlg).getByLabelText(t('korisnici.uloga')), { target: { value: 'viewer' } });
		await fireEvent.change(scope, { target: { value: 'label:tim=web' } });
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.dodajDodjelu') }));
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.spremi') }));
		expect(within(dlg).getByRole('alert')).toHaveTextContent(t('korisnici.lozinkaKratka'));
		expect(calls.some((c) => c.method === 'POST')).toBe(false);

		await fireEvent.input(within(dlg).getByLabelText(t('korisnici.lozinka')), { target: { value: 'dovoljno-duga-lozinka' } });
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(calls.find((c) => c.method === 'POST')!.body).toEqual({
			username: 'marko',
			displayName: '',
			password: 'dovoljno-duga-lozinka'
		});
		expect(calls.find((c) => c.method === 'PUT')).toEqual({
			method: 'PUT',
			url: '/api/users/marko/assignments',
			body: [{ role: 'viewer', scope: 'label:tim=web' }]
		});
	});

	it('userModalClusterOnlyRolesAndResumableCreate: admin samo na klasteru; ponovno spremanje ne stvara račun dvaput', async () => {
		let puts = 0;
		const calls = stub(BASE, (c) => {
			if (c.method === 'POST' && c.url === '/api/users') return { status: 201, body: {} };
			if (c.method === 'PUT') return ++puts === 1 ? { status: 500, body: { error: 'git nedostupan' } } : { body: { commit: 'c1' } };
			return undefined;
		});
		render(UsersPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('korisnici.dodaj') }));
		const dlg = screen.getByRole('dialog');
		const role = within(dlg).getByLabelText(t('korisnici.uloga')) as HTMLSelectElement;
		const scope = within(dlg).getByLabelText(t('korisnici.opseg')) as HTMLSelectElement;
		expect([...role.options].map((o) => o.value)).toContain('admin');
		await waitFor(() => expect([...scope.options].map((o) => o.value)).toContain('label:tim=web'));
		await fireEvent.change(scope, { target: { value: 'label:tim=web' } });
		await waitFor(() => expect([...role.options].map((o) => o.value)).not.toContain('admin'));

		await fireEvent.input(within(dlg).getByLabelText(t('korisnici.korisnik')), { target: { value: 'marko' } });
		await fireEvent.input(within(dlg).getByLabelText(t('korisnici.lozinka')), { target: { value: 'dovoljno-duga-lozinka' } });
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.dodajDodjelu') }));
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.spremi') }));
		expect(await within(dlg).findByRole('alert')).toHaveTextContent('git nedostupan');
		// račun je stvoren: ime je zaključano, lozinka se ne traži ponovno, drugi pokušaj šalje samo dodjele
		expect(within(dlg).getByLabelText(t('korisnici.korisnik'))).toBeDisabled();
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.spremi') }));
		await waitFor(() => expect(calls.filter((c) => c.method === 'PUT')).toHaveLength(2));
		expect(calls.filter((c) => c.method === 'POST' && c.url === '/api/users')).toHaveLength(1);
		expect(calls.filter((c) => c.method === 'PUT')[1].body).toEqual([{ role: 'viewer', scope: 'label:tim=web' }]);
	});

	it('ldapSyncPollStopsOnDestroy: napuštanje stranice prekida praćenje posla', async () => {
		vi.useFakeTimers({ shouldAdvanceTime: true });
		try {
			const calls = stub(
				{ ...BASE, '/api/jobs/j1': { id: 'j1', status: 'running', steps: [] } },
				(c) => (c.method === 'POST' && c.url === '/api/ldap/sync' ? { status: 202, body: { jobId: 'j1' } } : undefined)
			);
			const page = render(UsersPage);
			await fireEvent.click(await screen.findByRole('button', { name: t('korisnici.sinkroniziraj') }));
			await waitFor(() => expect(calls.some((c) => c.url === '/api/jobs/j1')).toBe(true));
			page.unmount();
			const before = calls.filter((c) => c.url === '/api/jobs/j1').length;
			await vi.advanceTimersByTimeAsync(5_000);
			expect(calls.filter((c) => c.url === '/api/jobs/j1').length).toBeLessThanOrEqual(before + 1);
			await vi.advanceTimersByTimeAsync(5_000);
			expect(calls.filter((c) => c.url === '/api/jobs/j1').length).toBeLessThanOrEqual(before + 1);
		} finally {
			vi.useRealTimers();
		}
	});

	it('viewAsUserModalReadOnly: „uredi“ je poveznica (radi i u onemogućenim Postavkama), obrazac samo za pregled', async () => {
		stub(BASE);
		session.me = { ...session.me!, viewAs: 'ana' };
		render(UsersPage);
		const tomo = (await screen.findByText('tomo')).closest('tr')!;
		const edit = within(tomo).getByRole('link', { name: t('korisnici.uredi') });
		expect(edit.tagName).toBe('A');
		await fireEvent.click(edit);
		const dlg = screen.getByRole('dialog');
		expect(within(dlg).getByTestId('user-modal-form')).toBeDisabled();
		expect(within(dlg).getByRole('button', { name: t('korisnici.spremi') })).toBeDisabled();
	});

	it('LDAP korisnik: bez lozinke, napomena o dodjelama iz grupa; brisanje traži potvrdu', async () => {
		const calls = stub(BASE);
		render(UsersPage);
		const ana = (await screen.findByText('ana')).closest('tr')!;
		await fireEvent.click(within(ana).getByRole('link', { name: t('korisnici.uredi') }));
		const dlg = screen.getByRole('dialog');
		expect(within(dlg).queryByLabelText(t('korisnici.lozinka'))).toBeNull();
		expect(dlg).toHaveTextContent(t('korisnici.ldapDodjele'));
		await fireEvent.click(within(dlg).getByRole('button', { name: t('korisnici.obrisi') }));
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('korisnici.obrisiPotvrdi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.url === '/api/users/ana')).toBe(true));
	});

	it('sinkronizacija LDAP-a: rezultat kao poruka, prisilno tek uz potvrdu', async () => {
		let n = 0;
		const calls = stub(
			{
				...BASE,
				'/api/jobs/j1': {
					id: 'j1',
					status: 'failed',
					code: 'LDAP_SYNC_THRESHOLD',
					steps: [{ name: 'Sinkronizacija', status: 'failed', detail: '5 od 6 korisnika nije pronađeno u LDAP-u; ništa nije promijenjeno. Provjeri postavke ili potvrdi sinkronizaciju (prisilno).' }]
				},
				'/api/jobs/j2': {
					id: 'j2',
					status: 'ok',
					steps: [{ name: 'Sinkronizacija', status: 'ok', detail: 'korisnika 6, onemogućeno 5, promijenjene grupe 0' }]
				}
			},
			(c) => (c.method === 'POST' && c.url === '/api/ldap/sync' ? { status: 202, body: { jobId: ++n === 1 ? 'j1' : 'j2' } } : undefined)
		);
		render(UsersPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('korisnici.sinkroniziraj') }));
		expect(await screen.findByText(/5 od 6 korisnika/)).toBeInTheDocument();
		expect(calls.find((c) => c.url === '/api/ldap/sync')!.body).toEqual({ force: false, confirmEmpty: false });
		await fireEvent.click(screen.getByRole('button', { name: t('korisnici.prisilno') }));
		expect(calls.filter((c) => c.url === '/api/ldap/sync')).toHaveLength(1);
		await fireEvent.click(screen.getByRole('button', { name: t('korisnici.prisilnoPotvrdi') }));
		expect(await screen.findByText(/onemogućeno 5/)).toBeInTheDocument();
		expect(calls.filter((c) => c.url === '/api/ldap/sync')[1].body).toEqual({ force: true, confirmEmpty: false });
	});

	it('sinkronizacija LDAP-a: prisilno po kodu posla, a ne po tekstu; prazan LDAP traži izričitu potvrdu', async () => {
		let n = 0;
		const calls = stub(
			{
				...BASE,
				'/api/jobs/e1': {
					id: 'e1',
					status: 'failed',
					code: 'LDAP_SYNC_EMPTY',
					steps: [{ name: 'Sinkronizacija', status: 'failed', detail: 'LDAP nije vratio nijednog poznatog korisnika' }]
				},
				'/api/jobs/e2': {
					id: 'e2',
					status: 'ok',
					steps: [{ name: 'Sinkronizacija', status: 'ok', detail: 'korisnika 2, onemogućeno 2, promijenjene grupe 0' }]
				},
				'/api/jobs/e3': {
					id: 'e3',
					status: 'failed',
					code: 'LDAP_UNAVAILABLE',
					steps: [{ name: 'Sinkronizacija', status: 'failed', detail: 'nema odgovora (prisilno)' }]
				}
			},
			(c) =>
				c.method === 'POST' && c.url === '/api/ldap/sync' ? { status: 202, body: { jobId: ['e1', 'e2', 'e3'][n++] } } : undefined
		);
		render(UsersPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('korisnici.sinkroniziraj') }));
		expect(await screen.findByText(/nijednog poznatog/)).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('korisnici.prisilno') }));
		expect(screen.getByText(t('korisnici.prisilnoPraznoPotvrda'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('korisnici.prisilnoPotvrdi') }));
		expect(await screen.findByText(/onemogućeno 2/)).toBeInTheDocument();
		expect(calls.filter((c) => c.url === '/api/ldap/sync')[1].body).toEqual({ force: true, confirmEmpty: true });
		// tekst „(prisilno)“ bez koda ne nudi prisilnu sinkronizaciju
		await fireEvent.click(screen.getByRole('button', { name: t('korisnici.sinkroniziraj') }));
		expect(await screen.findByText(/nema odgovora/)).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('korisnici.prisilno') })).toBeNull();
	});
});

describe('Postavke → Uloge i prava', () => {
	it('adminColumnLocked', async () => {
		stub(BASE);
		render(RolesPage);
		const adminBox = await screen.findByRole('checkbox', { name: 'Admin klastera: svc.view' });
		expect(adminBox).toBeDisabled();
		expect(adminBox).toBeChecked();
		expect(screen.getByRole('checkbox', { name: 'Čitač: svc.view' })).toBeEnabled();
		const head = screen.getAllByRole('columnheader');
		expect(head[1]).toHaveTextContent(t('uloge.zakljucano'));
		expect(head[2]).toHaveTextContent(t('uloge.ugradena'));
		expect(within(head[3]).getByRole('button', { name: t('uloge.obrisi') })).toBeInTheDocument();
		// skupine prava
		expect(screen.getByText(t('uloge.grupa.infrastruktura'))).toBeInTheDocument();
		expect(screen.getByText(/Prava Infrastruktura i Klaster vrijede samo/)).toBeInTheDocument();
		// opis prava iz hr.json, ne tekst kontrolera (PERMS u testu imaju drugačiji label)
		expect(screen.getByText(t('pravo.opis.svc.view'))).toBeInTheDocument();
		expect(screen.queryByText('pregled, metrike, stanje')).toBeNull();
	});

	it('spremanje pokazuje sažetak promjena prije commita', async () => {
		const calls = stub(BASE, (c) => (c.method === 'PUT' ? { body: { commit: 'c0ffee1' } } : undefined));
		render(RolesPage);
		await fireEvent.click(await screen.findByRole('checkbox', { name: 'Čitač: svc.logs' }));
		await fireEvent.click(screen.getByRole('button', { name: t('uloge.spremi') }));
		const summary = screen.getByRole('alertdialog');
		expect(summary).toHaveTextContent('Čitač');
		expect(summary).toHaveTextContent('− svc.logs');
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		await fireEvent.click(within(summary).getByRole('button', { name: t('uloge.spremiPotvrdi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(put.url).toBe('/api/rbac/roles');
		expect(put.body).toEqual({
			expectedHead: 'h1',
			roles: [
				{ id: 'viewer', name: 'Čitač', perms: ['svc.view', 'node.view'] },
				{ id: 'racunovodstvo', name: 'Računovodstvo', perms: ['svc.view'] }
			]
		});
	});

	it('neispravan rbac.yml: uređivač teksta i spremanje uz potvrdu', async () => {
		const calls = stub(
			{ '/api/rbac/raw': { head: 'h9', yaml: 'roles: [\n', invalid: 'dvostruki ključ' } },
			(c) => {
				if (c.method === 'GET' && c.url === '/api/rbac') {
					return { status: 403, body: { code: 'RBAC_INVALID', error: 'rbac.yml nije ispravan' } };
				}
				if (c.method === 'PUT') return { body: { commit: 'f1x' } };
				return undefined;
			}
		);
		render(RolesPage);
		const editor = (await screen.findByLabelText(t('uloge.rawNaslov'))) as HTMLTextAreaElement;
		expect(editor.value).toBe('roles: [\n');
		expect(screen.getByText(/dvostruki ključ/)).toBeInTheDocument();
		await fireEvent.input(editor, { target: { value: 'roles: []\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('uloge.rawSpremi') }));
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('uloge.rawSpremiPotvrdi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(calls.find((c) => c.method === 'PUT')).toEqual({
			method: 'PUT',
			url: '/api/rbac/raw',
			body: { yaml: 'roles: []\n', expectedHead: 'h9' }
		});
	});
});

const LDAP = {
	head: 'h2',
	hasPassword: true,
	lastSync: '2026-11-10T07:00:00Z',
	lastError: null,
	settings: {
		enabled: true,
		url: 'ldaps://ldap.example.hr',
		startTls: false,
		bindDn: 'cn=spaas,dc=example,dc=hr',
		userBase: 'ou=people,dc=example,dc=hr',
		userFilter: '(objectClass=inetOrgPerson)',
		uidAttr: 'uid',
		mailAttr: 'mail',
		nameAttr: 'displayName',
		groupBase: 'ou=groups,dc=example,dc=hr',
		memberAttr: 'memberOf',
		syncMinutes: 15,
		caCertPem: null,
		groups: [{ group: 'cn=office,ou=groups,dc=example,dc=hr', role: 'viewer', scope: 'label:tim=office' }]
	}
};

describe('Postavke → LDAP', () => {
	it('ldapPasswordNeverPrefilled', async () => {
		const calls = stub({ ...BASE, '/api/ldap': LDAP }, (c) => (c.method === 'PUT' ? { body: { commit: 'abc', warnings: [] } } : undefined));
		render(LdapPage);
		const pw = (await screen.findByLabelText(t('ldapPostavke.bindLozinka'))) as HTMLInputElement;
		expect(pw.type).toBe('password');
		expect(pw.value).toBe('');
		expect(pw.placeholder).toBe(t('ldapPostavke.lozinkaSpremljena'));
		expect((screen.getByLabelText(t('ldapPostavke.bindDn')) as HTMLInputElement).value).toBe('cn=spaas,dc=example,dc=hr');

		// prazna lozinka se ne šalje (ostaje spremljena)
		await fireEvent.click(screen.getByRole('button', { name: t('ldapPostavke.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const first = calls.find((c) => c.method === 'PUT')!.body as { bindPassword: string | null; expectedHead: string };
		expect(first.bindPassword).toBeNull();
		expect(first.expectedHead).toBe('h2');
		// samo vanjski LDAP: nema izbora servisa u klasteru ni polja service
		expect(document.getElementById('ldap-svc')).toBeNull();
		expect(Object.keys((first as unknown as { settings: object }).settings)).not.toContain('service');
		// bez upozorenja: samo toast
		const { toasts, clearToasts } = await import('#lib/toast.svelte.ts');
		const saved = t('ldapPostavke.spremljeno', { commit: 'abc' });
		await waitFor(() => expect(toasts.list.map((x) => x.title)).toContain(saved));
		expect(screen.queryByText(saved)).toBeNull();
		clearToasts();
		await waitFor(() => expect(screen.getByRole('button', { name: t('ldapPostavke.spremi') })).toBeEnabled());

		// upisana lozinka ide jednom i polje se prazni
		await fireEvent.input(pw, { target: { value: 'tajna-lozinka' } });
		await fireEvent.click(screen.getByRole('button', { name: t('ldapPostavke.spremi') }));
		await waitFor(() => expect(calls.filter((c) => c.method === 'PUT')).toHaveLength(2));
		expect((calls.filter((c) => c.method === 'PUT')[1].body as { bindPassword: string }).bindPassword).toBe('tajna-lozinka');
		await waitFor(() => expect((screen.getByLabelText(t('ldapPostavke.bindLozinka')) as HTMLInputElement).value).toBe(''));
		// nijedan tekst stranice ne sadrži lozinku
		expect(document.body.textContent).not.toContain('tajna-lozinka');
	});

	it('ldapDisableOrNewAddressNeedsConfirm', async () => {
		const calls = stub({ ...BASE, '/api/ldap': LDAP }, (c) => (c.method === 'PUT' ? { body: { commit: 'abc', warnings: [] } } : undefined));
		render(LdapPage);
		const enabled = (await screen.findByLabelText(t('ldapPostavke.ukljucen'))) as HTMLInputElement;
		await fireEvent.click(enabled);
		await fireEvent.click(screen.getByRole('button', { name: t('ldapPostavke.spremi') }));
		const dialog = await screen.findByRole('alertdialog');
		expect(dialog).toHaveTextContent(t('ldapPostavke.potvrdaIskljuci'));
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		await fireEvent.click(within(dialog).getByRole('button', { name: t('potvrda.odustani') }));
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);

		await fireEvent.click(enabled);
		await fireEvent.input(screen.getByLabelText('URL'), { target: { value: 'ldaps://novi.example.hr' } });
		await fireEvent.click(screen.getByRole('button', { name: t('ldapPostavke.spremi') }));
		const second = await screen.findByRole('alertdialog');
		expect(second).toHaveTextContent(t('ldapPostavke.potvrdaAdresa'));
		await fireEvent.click(within(second).getByRole('button', { name: t('ldapPostavke.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect((calls.find((c) => c.method === 'PUT')!.body as { settings: { url: string } }).settings.url).toBe(
			'ldaps://novi.example.hr'
		);
	});

	it('test veze i mapiranje grupa', async () => {
		const calls = stub({ ...BASE, '/api/ldap': LDAP }, (c) =>
			c.url === '/api/ldap/test' ? { body: { lines: ['ok veza ldaps, TLSv1.3', 'ok bind kao cn=spaas'] } } : c.method === 'PUT' ? { body: { commit: 'x', warnings: [] } } : undefined
		);
		render(LdapPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('ldapPostavke.testirajVezu') }));
		expect(await screen.findByText(/bind kao cn=spaas/)).toBeInTheDocument();
		expect((calls.find((c) => c.url === '/api/ldap/test')!.body as { bindPassword: unknown }).bindPassword).toBeNull();

		const row = screen.getByText('cn=office,ou=groups,dc=example,dc=hr').closest('tr')!;
		expect(row).toHaveTextContent('Čitač');
		expect(row).toHaveTextContent('oznaka tim=office');
		await fireEvent.click(within(row).getByRole('button', { name: t('ldapPostavke.ukloni') }));
		await fireEvent.input(screen.getByLabelText(t('ldapPostavke.grupa')), { target: { value: 'cn=web,ou=groups,dc=example,dc=hr' } });
		await fireEvent.change(screen.getByLabelText(t('ldapPostavke.mapUloga')), { target: { value: 'racunovodstvo' } });
		await fireEvent.click(screen.getByRole('button', { name: t('ldapPostavke.dodajMapiranje') }));
		await fireEvent.click(screen.getByRole('button', { name: t('ldapPostavke.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const body = calls.find((c) => c.method === 'PUT')!.body as { settings: { groups: unknown[] } };
		expect(body.settings.groups).toEqual([{ group: 'cn=web,ou=groups,dc=example,dc=hr', role: 'racunovodstvo', scope: 'cluster' }]);
	});
});

describe('Postavke → Audit log', () => {
	it('auditPagingUsesBefore', async () => {
		const row = (id: number) => ({ id, ts: '2026-11-10T08:00:00Z', username: 'ana', action: 'prijava', object: `obj-${id}`, detail: null, ip: null });
		const calls = stub({ '/api/audit/actions': ['prijava', 'izmjena uloga'], '/api/audit/verify': { ok: false, brokenAt: 17 }, '/api/users': USERS }, (c) => {
			if (c.method !== 'GET' || !c.url.startsWith('/api/audit?')) return undefined;
			return c.url.includes('before=41')
				? { body: { entries: [row(40), row(39)], next: null } }
				: { body: { entries: [row(42), row(41)], next: 41 } };
		});
		render(AuditPage);
		expect(await screen.findByText('obj-41')).toBeInTheDocument();
		expect(screen.getByText(t('audit.lanacPrekinut', { id: 17 }))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('audit.starije') }));
		expect(await screen.findByText('obj-39')).toBeInTheDocument();
		expect(screen.getByText('obj-42')).toBeInTheDocument();
		const pages = calls.filter((c) => c.url.startsWith('/api/audit?'));
		expect(pages[pages.length - 1].url).toContain('before=41');
		expect(screen.queryByRole('button', { name: t('audit.starije') })).toBeNull();

		// filter radnje ide u upit i kreće ispočetka (bez before)
		await fireEvent.change(screen.getByLabelText(t('audit.radnja')), { target: { value: 'izmjena uloga' } });
		await waitFor(() => expect(calls.some((c) => c.url.includes('action=izmjena%20uloga'))).toBe(true));
		expect(calls.find((c) => c.url.includes('action=izmjena%20uloga'))!.url).not.toContain('before=');
	});

	it('bez users.manage filter korisnika ne traži /api/users', async () => {
		session.me = { ...session.me!, cluster: ['audit.view'] };
		const calls = stub({ '/api/audit/actions': [], '/api/audit/verify': { ok: true, brokenAt: null } }, (c) =>
			c.url.startsWith('/api/audit?') ? { body: { entries: [], next: null } } : undefined
		);
		render(AuditPage);
		expect(await screen.findByText(t('audit.lanacIspravan'))).toBeInTheDocument();
		expect(calls.some((c) => c.url === '/api/users')).toBe(false);
	});
});
