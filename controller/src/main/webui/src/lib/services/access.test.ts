import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import type { AccessRow } from '#lib/api.ts';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { accessKind } = await import('./access');
const { default: AccessTab } = await import('./AccessTab.svelte');

type Call = { method: string; url: string; body: unknown };

const ROWS: AccessRow[] = [
	{ user: 'admin', source: 'local', role: 'admin', roleName: 'Admin klastera', scope: 'cluster', origin: 'izravno' },
	{ user: 'ana', source: 'local', role: 'owner', roleName: 'Vlasnik servisa', scope: 'service:wiki', origin: 'izravno' },
	{ user: 'ivo', source: 'local', role: 'viewer', roleName: 'Čitač', scope: 'label:tim=web', origin: 'izravno' },
	{
		user: 'petra',
		source: 'ldap',
		role: 'dev',
		roleName: 'Developer',
		scope: 'service:wiki',
		origin: 'LDAP cn=dev,ou=groups,dc=x'
	},
	{ user: 'zoran', source: null, role: 'owner', roleName: 'Vlasnik servisa', scope: 'service:wiki', origin: 'app.yml' },
	{ user: 'breakglass', source: 'local', role: 'admin', roleName: 'Admin klastera', scope: 'cluster', origin: 'ugrađeno' },
	{ user: 'admin', source: 'local', role: 'dev', roleName: 'Developer', scope: 'service:wiki', origin: 'izravno' }
];

const ALL_ROLES = [
	{ id: 'owner', name: 'Vlasnik servisa' },
	{ id: 'dev', name: 'Developer' },
	{ id: 'viewer', name: 'Čitač' }
];

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(roles = ALL_ROLES): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			if (url === '/api/services/wiki/access' && method === 'GET') return json(ROWS);
			if (url === '/api/services/wiki/access/options')
				return json({
					users: [
						{ username: 'ana', displayName: null, source: 'local' },
						{ username: 'marko', displayName: null, source: 'local' }
					],
					roles
				});
			return json({ commit: 'abc' });
		})
	);
	return calls;
}

function viewer() {
	session.me = {
		username: 'ivo',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster: [],
		services: { wiki: ['svc.view', 'svc.logs'] },
		anyService: ['svc.view', 'svc.logs'],
		rbacInvalid: null
	};
}

afterEach(() => vi.unstubAllGlobals());

describe('kartica Pristup', () => {
	it('accessTabDenyWithoutPerm: bez svc.access samo popis i Deny, bez dodjele i uklanjanja', async () => {
		viewer();
		const calls = stub();
		render(AccessTab, { service: 'wiki', team: 'web' });
		expect(await screen.findByText('petra')).toBeInTheDocument();
		const deny = document.querySelector('[data-perm="svc.access"]');
		expect(deny).not.toBeNull();
		expect(deny!.textContent).toContain(t('pravo.opis.svc.access'));
		expect(screen.queryByRole('button', { name: t('pristup.dodijeli') })).toBeNull();
		expect(screen.queryByText(t('pristup.ukloni'))).toBeNull();
		// izbor korisnika i uloga traži svc.access: ne traži se
		expect(calls.some((c) => c.url.endsWith('/access/options'))).toBe(false);
		expect(screen.getByText(t('pristup.napomena', { tim: 'web' }))).toBeInTheDocument();
	});

	it('ukloni samo za izravnu dodjelu na servis; LDAP i app.yml imaju oznaku', async () => {
		const calls = stub();
		render(AccessTab, { service: 'wiki', team: 'web' });
		const row = (u: string) => within(screen.getByRole('table')).getAllByText(u)[0].closest('tr') as HTMLElement;
		await screen.findByText('petra');
		expect(within(row('ana')).getByRole('button', { name: /ukloni/ })).toBeInTheDocument();
		expect(within(row('admin')).queryByRole('button')).toBeNull();
		expect(within(row('ivo')).queryByRole('button')).toBeNull();
		expect(within(row('petra')).getByText(t('pristup.izLdapa'))).toBeInTheDocument();
		expect(within(row('petra')).getByText('cn=dev,ou=groups,dc=x')).toBeInTheDocument();
		expect(within(row('zoran')).getByText(t('pristup.izAppYml'))).toBeInTheDocument();
		// porijeklo iz prijevoda, ne sirovi tekst kontrolera
		expect(within(row('zoran')).getByText(t('pristup.porijekloAppYml'))).toBeInTheDocument();
		expect(within(row('breakglass')).getByText(t('pristup.porijekloUgradeno'))).toBeInTheDocument();

		await fireEvent.click(within(row('ana')).getByRole('button', { name: /ukloni/ }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE')).toBe(true));
		expect(calls.find((c) => c.method === 'DELETE')).toMatchObject({
			url: '/api/services/wiki/access',
			body: { user: 'ana', role: 'owner' }
		});
	});

	it('dodjela: izbor korisnika i uloge iz ponude kontrolera (bez admina i operatera)', async () => {
		const calls = stub();
		render(AccessTab, { service: 'wiki' });
		const users = (await screen.findByRole('combobox', { name: t('pristup.korisnik') })) as HTMLSelectElement;
		await waitFor(() => expect(users.options.length).toBe(2));
		const roles = screen.getByRole('combobox', { name: t('pristup.uloga') }) as HTMLSelectElement;
		expect([...roles.options].map((o) => o.value)).toEqual(['owner', 'dev', 'viewer']);
		await fireEvent.change(users, { target: { value: 'marko' } });
		await fireEvent.change(roles, { target: { value: 'viewer' } });
		await fireEvent.click(screen.getByRole('button', { name: t('pristup.dodijeli') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
		expect(calls.find((c) => c.method === 'POST')).toMatchObject({
			url: '/api/services/wiki/access',
			body: { user: 'marko', role: 'viewer' }
		});
		expect(await screen.findByText(t('pristup.dodijeljenoKorisniku', { korisnik: 'marko' }))).toBeInTheDocument();
		// prava prijavljenog korisnika se ponovno čitaju (dodjela mu može promijeniti prava)
		await waitFor(() => expect(calls.some((c) => c.url === '/api/auth/me')).toBe(true));
	});

	it('breakglass je „ugrađeno“; ukloni samo za uloge koje smije dodijeliti; vlastita dodjela uz potvrdu', async () => {
		const calls = stub([{ id: 'dev', name: 'Developer' }]);
		render(AccessTab, { service: 'wiki' });
		const row = (u: string, role = '') =>
			within(screen.getByRole('table'))
				.getAllByText(u)
				.map((x) => x.closest('tr') as HTMLElement)
				.find((tr) => !role || within(tr).queryByText(role))!;
		await screen.findByText('petra');
		await waitFor(() => expect(within(row('admin', 'Developer')).queryByRole('button')).not.toBeNull());
		expect(within(row('breakglass')).getByText(t('pristup.ugradeno'))).toBeInTheDocument();
		expect(within(row('breakglass')).queryByText(t('pristup.izAppYml'))).toBeNull();
		// owner nije u ponudi dodjeljivača: kontroler bi odbio
		expect(within(row('ana')).queryByRole('button')).toBeNull();

		// vlastita dodjela (admin u vitest-setupu): potvrda prije DELETE
		await fireEvent.click(within(row('admin', 'Developer')).getByRole('button'));
		const dialog = await screen.findByRole('alertdialog');
		expect(dialog).toHaveTextContent(t('pristup.potvrdaSebe', { uloga: 'Developer' }));
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		await fireEvent.click(within(dialog).getByRole('button', { name: t('pristup.ukloni') }));
		await waitFor(() =>
			expect(calls.find((c) => c.method === 'DELETE')).toMatchObject({ body: { user: 'admin', role: 'dev' } })
		);
	});

	it('accessKind razlikuje izvore', () => {
		expect(ROWS.map((r) => accessKind(r, 'wiki'))).toEqual([
			'directOther',
			'direct',
			'directOther',
			'ldap',
			'appYml',
			'builtin',
			'direct'
		]);
	});
});
