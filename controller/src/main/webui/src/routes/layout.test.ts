import { afterEach, describe, expect, it, vi } from 'vitest';
import { createRawSnippet } from 'svelte';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import type { Me } from '#lib/access.ts';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/') } }));

const { default: Layout } = await import('./+layout.svelte');

type Call = { method: string; url: string; body: unknown };

const children = createRawSnippet(() => ({ render: () => '<p>sadržaj</p>' }));
// LayoutProps traži i data/params koje SvelteKit daje rasporedu; test daje samo sadržaj
const props = { children, data: {}, params: {} } as never;

function me(over: Partial<Me> = {}): Me {
	return {
		username: 'hrvoje',
		displayName: 'Hrvoje',
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster: [],
		services: {},
		anyService: [],
		rbacInvalid: null,
		...over
	};
}

function stub(data: Record<string, unknown> = {}) {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : null });
			if (method !== 'GET') return new Response(null, { status: 204 });
			return new Response(JSON.stringify(data[url] ?? {}), { status: 200 });
		})
	);
	return calls;
}

const navLinks = () =>
	within(screen.getByRole('navigation'))
		.getAllByRole('link')
		.map((a) => a.textContent);

afterEach(() => {
	vi.unstubAllGlobals();
	session.status = null;
});

describe('zaglavlje prema pravima', () => {
	it('navHidesNodesWithoutNodeView', () => {
		stub();
		session.me = me({ services: { nextcloud: ['svc.view', 'svc.control'] }, anyService: ['svc.view', 'svc.control'] });
		render(Layout, props);
		expect(navLinks()).toEqual([t('nav.pregled'), t('nav.servisi'), t('nav.backupi'), t('nav.povijest')]);
		expect(screen.queryByRole('link', { name: t('nav.noviServis') })).toBeNull();
		expect(screen.getByText('sadržaj')).toBeInTheDocument();
	});

	it('s node.view i svc.create na oznaci: nodeovi, promet i novi servis', () => {
		stub();
		session.me = me({ cluster: ['node.view'], anyService: ['svc.view', 'svc.create'] });
		render(Layout, props);
		expect(navLinks()).toEqual([
			t('nav.pregled'),
			t('nav.servisi'),
			t('nav.nodeovi'),
			t('nav.backupi'),
			t('nav.rute'),
			t('nav.povijest')
		]);
		expect(screen.getByRole('link', { name: t('nav.noviServis') })).toBeInTheDocument();
	});

	it('postavke vode na prvu karticu koju korisnik smije vidjeti', () => {
		stub();
		session.me = me({ cluster: ['cluster.settings'] });
		const { unmount } = render(Layout, props);
		expect(screen.getByRole('link', { name: t('nav.postavke') })).toHaveAttribute('href', '/settings/backup');
		unmount();
		// users.manage bez cluster.settings: Korisnici; samo audit.view: Audit log
		session.me = me({ cluster: ['users.manage'] });
		const second = render(Layout, props);
		expect(screen.getByRole('link', { name: t('nav.postavke') })).toHaveAttribute('href', '/settings/users');
		second.unmount();
		session.me = me({ cluster: ['audit.view'] });
		const third = render(Layout, props);
		expect(screen.getByRole('link', { name: t('nav.postavke') })).toHaveAttribute('href', '/settings/audit');
		third.unmount();
		session.me = me();
		render(Layout, props);
		expect(screen.queryByRole('link', { name: t('nav.postavke') })).toBeNull();
	});

	it('viewAsBannerAndDisabledButtons', async () => {
		const calls = stub({ '/api/auth/me': me() });
		session.me = me({
			viewAs: 'ana',
			services: { nextcloud: ['svc.view', 'svc.create'] },
			anyService: ['svc.view', 'svc.create']
		});
		session.viewAsLabel = '(ldap): Vlasnik servisa na servis nextcloud';
		render(Layout, props);

		const banner = screen.getByRole('status', { name: t('prikaziKao.banner') });
		expect(banner).toHaveTextContent(t('prikaziKao.gledasKao', { ime: 'ana' }));
		expect(banner).toHaveTextContent('(ldap): Vlasnik servisa na servis nextcloud');
		// u načinu „prikaži kao“ ništa se ne mijenja: ni novi servis
		expect(screen.queryByRole('link', { name: t('nav.noviServis') })).toBeNull();
		expect(screen.getByRole('button', { name: t('nav.noviServis') })).toBeDisabled();

		await fireEvent.click(within(banner).getByRole('button', { name: t('prikaziKao.natrag', { ime: 'hrvoje' }) }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.url === '/api/auth/view-as')).toBe(true));
	});

	it('izbornik: prikaži kao s korisnicima i ulogama, samo uz users.manage', async () => {
		const calls = stub({
			'/api/users': [
				{ username: 'hrvoje', source: 'local', grants: [{ role: 'admin', scope: 'cluster', origin: 'izravno' }], disabled: false },
				{ username: 'breakglass', source: 'local', grants: [{ role: 'admin', scope: 'cluster', origin: 'ugrađeno' }], disabled: false },
				{ username: 'ana', source: 'ldap', grants: [{ role: 'owner', scope: 'service:nextcloud', origin: 'LDAP cn=dev' }], disabled: false },
				{ username: 'stari', source: 'local', grants: [], disabled: true }
			],
			'/api/rbac': { head: 'h', roles: [{ id: 'admin', name: 'Admin klastera' }, { id: 'owner', name: 'Vlasnik servisa' }] },
			'/api/auth/me': me({ viewAs: 'ana', services: { nextcloud: ['svc.view'] } })
		});
		session.me = me({ cluster: ['users.manage'] });
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));

		const menu = await screen.findByRole('menu');
		const ana = await within(menu).findByRole('menuitem', { name: /ana/ });
		expect(ana).toHaveTextContent('Vlasnik servisa, servis nextcloud');
		// sebe, breakglass i onemogućene se ne gleda
		expect(within(menu).queryByRole('menuitem', { name: /breakglass|stari|^hrvoje/ })).toBeNull();

		await fireEvent.click(ana);
		await waitFor(() =>
			expect(calls.find((c) => c.method === 'POST')).toMatchObject({ url: '/api/auth/view-as', body: { username: 'ana' } })
		);
		await waitFor(() => expect(session.me?.viewAs).toBe('ana'));
		expect(session.viewAsLabel).toBe(t('prikaziKao.opis', { izvor: 'ldap', uloge: 'Vlasnik servisa na servis nextcloud' }));
		expect(screen.getByRole('status', { name: t('prikaziKao.banner') })).toHaveTextContent(
			'(ldap): Vlasnik servisa na servis nextcloud'
		);
	});

	it('bez users.manage izbornik nema „prikaži kao“', async () => {
		const calls = stub();
		session.me = me({ services: { nextcloud: ['svc.view'] } });
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		const menu = screen.getByRole('menu');
		expect(within(menu).queryByText(t('prikaziKao.naslov'))).toBeNull();
		expect(within(menu).getByRole('menuitem', { name: t('nav.odjava') })).toBeInTheDocument();
		expect(calls.some((c) => c.url === '/api/users')).toBe(false);
	});

	it('neispravan rbac.yml i pažnja breakglassa su banneri', async () => {
		const calls = stub();
		session.me = me({ cluster: ['users.manage'], rbacInvalid: 'Konfiguracija prava nije ispravna' });
		session.status = {
			head: 'abc1234',
			repoError: null,
			driftError: null,
			cluster: 'prod',
			baseDomain: null,
			nodes: [],
			clusterAttention: [{ kind: 'breakglass-used', severity: 'warn', message: 'Prijava breakglassom 11. 11.' }]
		};
		render(Layout, props);
		expect(screen.getByText(t('rbac.neispravan'), { exact: false })).toHaveTextContent('Konfiguracija prava nije ispravna');
		expect(screen.getByText('Prijava breakglassom 11. 11.')).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('breakglass.pregledano') }));
		await waitFor(() =>
			expect(calls.some((c) => c.method === 'DELETE' && c.url === '/api/auth/breakglass-used')).toBe(true)
		);
	});
});
