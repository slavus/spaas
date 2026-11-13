import { afterEach, describe, expect, it, vi } from 'vitest';
import { createRawSnippet } from 'svelte';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import type { Me } from '#lib/access.ts';
import { ago } from '#lib/format.ts';
import { TRANSLATIONS_GUIDE } from '#lib/i18n/languages.ts';
import { t } from '#lib/i18n/t.ts';
import { session, SYNC_REFRESH_MS } from '#lib/session.svelte.ts';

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
			t('nav.promet'),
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
		expect(screen.getByRole('link', { name: t('nav.postavke') })).toHaveAttribute('href', '/settings/cluster');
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
		expect(session.viewAsLabel).toBe(
			t('prikaziKao.opis', { izvor: t('izbornik.izvor.ldap'), uloge: 'Vlasnik servisa na servis nextcloud' })
		);
		expect(screen.getByRole('status', { name: t('prikaziKao.banner') })).toHaveTextContent(
			'(LDAP): Vlasnik servisa na servis nextcloud'
		);
	});

	it('userMenuKeyboardAndClickOutside: fokus na prvu stavku, strelice kruže, Escape vraća fokus, klik izvan zatvara', async () => {
		stub();
		session.me = me({ services: { nextcloud: ['svc.view'] } });
		render(Layout, props);
		const avatar = screen.getByRole('button', { name: t('izbornik.otvori') });
		await fireEvent.click(avatar);
		const menu = screen.getByRole('menu');
		// stavke redom: jezici (menuitemradio) pa ostale
		const items = [...menu.querySelectorAll<HTMLElement>('[role="menuitem"], [role="menuitemradio"]')];
		expect(items.length).toBe(within(menu).getAllByRole('menuitem').length + 12);
		await waitFor(() => expect(document.activeElement).toBe(items[0]));
		await fireEvent.keyDown(menu, { key: 'ArrowDown' });
		expect(document.activeElement).toBe(items[1]);
		await fireEvent.keyDown(menu, { key: 'ArrowUp' });
		await fireEvent.keyDown(menu, { key: 'ArrowUp' });
		expect(document.activeElement).toBe(items[items.length - 1]);
		await fireEvent.keyDown(menu, { key: 'Home' });
		expect(document.activeElement).toBe(items[0]);
		await fireEvent.keyDown(menu, { key: 'End' });
		expect(document.activeElement).toBe(items[items.length - 1]);
		await fireEvent.keyDown(menu, { key: 'ArrowUp' });
		expect(document.activeElement).toBe(items[items.length - 2]);
		await fireEvent.keyDown(window, { key: 'Escape' });
		expect(screen.queryByRole('menu')).toBeNull();
		expect(document.activeElement).toBe(avatar);

		await fireEvent.click(avatar);
		expect(screen.getByRole('menu')).toBeInTheDocument();
		await fireEvent.pointerDown(document.body);
		expect(screen.queryByRole('menu')).toBeNull();
	});

	it('userMenuLanguage: izbor jezika mijenja <html lang dir> i sprema se uz korisnika, i u načinu „prikaži kao“', async () => {
		const calls = stub();
		session.me = me({ viewAs: 'ana' });
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		const menu = screen.getByRole('menu');
		const radios = within(menu).getAllByRole('menuitemradio');
		expect(radios.map((r) => r.querySelector('small')?.textContent?.slice(0, 2))).toEqual([
			'hr', 'en', 'zh', 'hi', 'es', 'fr', 'ar', 'pt', 'ru', 'de', 'ja', 'it'
		]);
		expect(within(menu).getByRole('menuitemradio', { name: /Hrvatski/ })).toHaveAttribute('aria-checked', 'true');
		// beta samo uz strojne prijevode
		expect(within(menu).getByRole('menuitemradio', { name: /English/ })).not.toHaveTextContent(t('jezik.beta'));
		expect(within(menu).getByRole('menuitemradio', { name: /العربية/ })).toHaveTextContent(t('jezik.beta'));

		await fireEvent.click(within(menu).getByRole('menuitemradio', { name: /العربية/ }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/auth/lang')).toBe(true));
		expect(calls.find((c) => c.url === '/api/auth/lang')?.body).toEqual({ lang: 'ar' });
		expect(document.documentElement.lang).toBe('ar');
		expect(document.documentElement.dir).toBe('rtl');
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());

		const { setLang } = await import('#lib/i18n/locale.svelte.ts');
		await setLang('hr');
	});

	it('betaChipOnMachineLanguages: strojni prijevodi nose oznaku beta, a aktivni beta jezik i napomenu s poveznicom', async () => {
		stub();
		session.me = me();
		const { setLang } = await import('#lib/i18n/locale.svelte.ts');
		await setLang('de');
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		const menu = screen.getByRole('menu');
		for (const name of [/中文/, /Deutsch/, /العربية/, /日本語/]) {
			const chip = within(menu).getByRole('menuitemradio', { name }).querySelector('.chip');
			expect(chip?.textContent).toBe(t('jezik.beta'));
		}
		const note = within(menu).getByText(t('jezik.strojni'));
		expect(note.closest('a')).toHaveAttribute('href', TRANSLATIONS_GUIDE);
		await setLang('hr');
	});

	it('noBetaOnHrEn: hrvatski i engleski nisu beta, a bez beta jezika nema napomene', async () => {
		stub();
		session.me = me();
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		const menu = screen.getByRole('menu');
		for (const name of [/Hrvatski/, /English/]) {
			expect(within(menu).getByRole('menuitemradio', { name }).querySelector('.chip')).toBeNull();
		}
		expect(within(menu).queryByText(t('jezik.strojni'))).toBeNull();
	});

	it('bootUsesUserLanguage: jezik spremljen uz korisnika ima prednost pred preglednikom', async () => {
		stub({ '/api/auth/me': me({ lang: 'de' }) });
		session.me = null;
		render(Layout, props);
		await waitFor(() => expect(document.documentElement.lang).toBe('de'));
		const { locale, setLang } = await import('#lib/i18n/locale.svelte.ts');
		expect(locale.lang).toBe('de');
		await setLang('hr');
	});

	it('ownPasswordChange:lokalni račun mijenja lozinku iz izbornika; LDAP ne, „prikaži kao“ onemogućeno', async () => {
		const calls = stub();
		session.me = me({ source: 'local' });
		const first = render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		await fireEvent.click(within(screen.getByRole('menu')).getByRole('menuitem', { name: t('lozinka.izbornik') }));
		const dialog = await screen.findByRole('dialog', { name: t('lozinka.naslov') });
		const old = within(dialog).getByLabelText(t('lozinka.stara'));
		await waitFor(() => expect(document.activeElement).toBe(old));
		await fireEvent.input(old, { target: { value: 'stara-lozinka-1' } });
		await fireEvent.input(within(dialog).getByLabelText(t('lozinka.nova')), { target: { value: 'kratka' } });
		await fireEvent.input(within(dialog).getByLabelText(t('lozinka.ponovi')), { target: { value: 'kratka' } });
		await fireEvent.click(within(dialog).getByRole('button', { name: t('lozinka.spremi') }));
		expect(within(dialog).getByRole('alert')).toHaveTextContent(t('lozinka.prekratka', { n: 12 }));
		expect(calls.some((c) => c.url === '/api/auth/password')).toBe(false);

		await fireEvent.input(within(dialog).getByLabelText(t('lozinka.nova')), { target: { value: 'nova-dovoljno-duga' } });
		await fireEvent.input(within(dialog).getByLabelText(t('lozinka.ponovi')), { target: { value: 'nova-dovoljno-duga' } });
		await fireEvent.click(within(dialog).getByRole('button', { name: t('lozinka.spremi') }));
		await waitFor(() =>
			expect(calls.find((c) => c.url === '/api/auth/password')).toMatchObject({
				method: 'POST',
				body: { old: 'stara-lozinka-1', new: 'nova-dovoljno-duga' }
			})
		);
		expect(await within(dialog).findByText(t('lozinka.promijenjena'))).toBeInTheDocument();
		first.unmount();

		session.me = me({ source: 'ldap' });
		const ldap = render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		expect(within(screen.getByRole('menu')).queryByRole('menuitem', { name: t('lozinka.izbornik') })).toBeNull();
		ldap.unmount();

		session.me = me({ source: 'local', viewAs: 'ana' });
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		expect(within(screen.getByRole('menu')).getByRole('menuitem', { name: t('lozinka.izbornik') })).toBeDisabled();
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

	it('moj SSH ključ iz izbornika: postavljanje, a u „prikaži kao“ samo pregled', async () => {
		const calls = stub({ '/api/auth/ssh-key': { key: null, fingerprint: null } });
		session.me = me();
		const { unmount } = render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		await fireEvent.click(within(screen.getByRole('menu')).getByRole('menuitem', { name: t('sshKljuc.moj') }));
		const dialog = await screen.findByRole('dialog');
		await within(dialog).findByText(t('sshKljuc.nema'));
		await fireEvent.input(within(dialog).getByLabelText(t('sshKljuc.novi')), {
			target: { value: 'ssh-ed25519 AAAAC3Nza laptop' }
		});
		await fireEvent.click(within(dialog).getByRole('button', { name: t('sshKljuc.spremi') }));
		await waitFor(() =>
			expect(calls.find((c) => c.method === 'PUT')).toMatchObject({
				url: '/api/auth/ssh-key',
				body: { key: 'ssh-ed25519 AAAAC3Nza laptop' }
			})
		);
		unmount();

		session.me = me({ viewAs: 'ana' });
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		const item = within(screen.getByRole('menu')).getByRole('menuitem', { name: new RegExp(t('sshKljuc.moj')) });
		// u „prikaži kao“ napomena da je to moj ključ, ne gledanog korisnika
		expect(item).toHaveTextContent(t('sshKljuc.mojUPrikaziKao', { ime: 'hrvoje' }));
		await fireEvent.click(item);
		const ro = await screen.findByRole('dialog');
		expect(within(ro).getByText(t('sshKljuc.samoCitanje'))).toBeInTheDocument();
		expect(within(ro).queryByRole('button', { name: t('sshKljuc.spremi') })).toBeNull();
	});

	it('moj SSH ključ: tko ga je postavio i napomena za LDAP bez sinkronizacije', async () => {
		stub({
			'/api/auth/ssh-key': { key: 'ssh-ed25519 AAAA spaas-user:hrvoje', fingerprint: 'SHA256:x', setBy: 'admin', ldapSyncOff: true }
		});
		session.me = me();
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		await fireEvent.click(within(screen.getByRole('menu')).getByRole('menuitem', { name: t('sshKljuc.moj') }));
		const dialog = await screen.findByRole('dialog');
		expect(await within(dialog).findByText(t('sshKljuc.postavio', { ime: 'admin' }))).toBeInTheDocument();
		expect(within(dialog).getByText(t('sshKljuc.ldapBezSinkronizacije'))).toBeInTheDocument();
	});

	it('breakglass nema „moj SSH ključ“', async () => {
		stub();
		session.me = me({ username: 'breakglass' });
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('izbornik.otvori') }));
		expect(within(screen.getByRole('menu')).queryByRole('menuitem', { name: t('sshKljuc.moj') })).toBeNull();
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

describe('zaglavlje: git i sinkronizacija', () => {
	const status = (over: Record<string, unknown> = {}) => ({
		head: 'abc1234def',
		repoError: null,
		driftError: null,
		cluster: 'prod',
		baseDomain: null,
		nodes: [],
		...over
	});

	afterEach(() => vi.useRealTimers());

	it('syncAgoTicks', async () => {
		vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
		vi.setSystemTime(new Date('2026-11-16T10:00:40Z'));
		stub();
		session.me = me({ cluster: ['node.view'] });
		session.status = status({ syncedAt: '2026-11-16T10:00:00Z' });
		render(Layout, props);
		const git = screen.getByTestId('gitst');
		expect(git).toHaveTextContent(t('git.stanje', { grana: 'main', commit: 'abc1234' }));
		expect(git).toHaveTextContent(t('zaglavlje.sync', { kada: ago('2026-11-16T10:00:00Z') }));
		const before = git.textContent;
		await vi.advanceTimersByTimeAsync(5000);
		expect(git).toHaveTextContent(t('zaglavlje.sync', { kada: ago('2026-11-16T10:00:00Z') }));
		expect(git.textContent).not.toEqual(before);
		expect(git).not.toHaveClass('bad');
	});

	it('syncAgoRefetchesSyncedAtWithoutTouchingHead', async () => {
		vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
		vi.setSystemTime(new Date('2026-11-16T10:05:00Z'));
		const calls = stub({
			'/api/status': status({ head: 'fff9999aaa', syncedAt: '2026-11-16T10:05:30Z', repoError: 'remote nedostupan' })
		});
		session.me = me({ cluster: ['node.view'] });
		session.status = status({ syncedAt: '2026-11-16T10:00:00Z' });
		render(Layout, props);
		const git = screen.getByTestId('gitst');
		expect(git).toHaveTextContent(t('zaglavlje.sync', { kada: ago('2026-11-16T10:00:00Z') }));
		await vi.advanceTimersByTimeAsync(SYNC_REFRESH_MS + 100);
		await waitFor(() => expect(git).toHaveTextContent(t('zaglavlje.sync', { kada: ago('2026-11-16T10:05:30Z') })));
		expect(calls.some((c) => c.url === '/api/status')).toBe(true);
		// HEAD ostaje (expectedHead obrasca ne smije skočiti), a greška repoa stiže
		expect(session.status?.head).toBe('abc1234def');
		expect(git).toHaveTextContent(t('git.stanje', { grana: 'main', commit: 'abc1234' }));
		expect(git).toHaveClass('bad');
	});

	it('syncRefreshSkippedInHiddenTab', async () => {
		vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
		const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
		try {
			const calls = stub();
			session.me = me({ cluster: ['node.view'] });
			session.status = status();
			render(Layout, props);
			await vi.advanceTimersByTimeAsync(SYNC_REFRESH_MS * 2);
			expect(calls.some((c) => c.url === '/api/status')).toBe(false);
		} finally {
			hidden.mockRestore();
		}
	});

	it('syncRefreshSkippedWithoutSyncRights', async () => {
		vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
		const calls = stub();
		session.me = me({ cluster: [] });
		session.status = status();
		render(Layout, props);
		await vi.advanceTimersByTimeAsync(SYNC_REFRESH_MS * 2);
		expect(calls.some((c) => c.url === '/api/status')).toBe(false);
	});

	it('repoErrorRed', () => {
		stub();
		session.me = me({ cluster: ['node.view'] });
		session.status = status({ syncedAt: null, repoError: 'remote nedostupan' });
		render(Layout, props);
		const git = screen.getByTestId('gitst');
		expect(git).toHaveClass('bad');
		expect(git).toHaveTextContent(t('zaglavlje.syncNikad'));
	});

	it('gumb za paletu otvara paletu naredbi', async () => {
		stub({ '/api/services': [] });
		session.me = me();
		session.status = status();
		render(Layout, props);
		await fireEvent.click(screen.getByRole('button', { name: t('paleta.otvoriOpis') }));
		expect(await screen.findByRole('dialog', { name: t('paleta.naslov') })).toBeInTheDocument();
	});
});
