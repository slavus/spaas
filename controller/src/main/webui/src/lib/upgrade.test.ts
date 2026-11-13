import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { upgradeLabel } = await import('./upgrade');
const { default: Registries } = await import('../routes/settings/registries/+page.svelte');

type Call = { method: string; url: string; body: string | null };

function stubApi(calls: Call[], registries: unknown[]) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			calls.push({ method, url, body: (init.body as string) ?? null });
			if (method === 'PUT' || method === 'DELETE') {
				return new Response(JSON.stringify({ commit: 'abcdef1234567' }), { status: 200 });
			}
			return new Response(JSON.stringify(registries), { status: 200 });
		})
	);
}

afterEach(() => vi.unstubAllGlobals());

describe('Nadogradnje', () => {
	it('upgradeChipShowsTag', () => {
		expect(upgradeLabel({ container: 'db', tag: '17-alpine', kind: 'MAJOR' })).toBe('17-alpine dostupan');
		// dugačak tag se skraćuje kao u mockupu (18 znakova i …)
		expect(upgradeLabel({ container: 'app', tag: '2024.11.05-alpine3.20-amd64', kind: 'PATCH' })).toBe(
			'2024.11.05-alpine3… dostupan'
		);
	});

	it('registryPasswordNeverRendered', async () => {
		const calls: Call[] = [];
		stubApi(calls, [
			{ host: 'ghcr.io', insecure: false, hasCredentials: true },
			{ host: 'localhost:5000', insecure: true, hasCredentials: false }
		]);
		render(Registries);
		expect(await screen.findByText('ghcr.io')).toBeTruthy();
		expect(screen.getByText(t('registryji.imaVjerodajnice'))).toBeTruthy();

		await fireEvent.click(screen.getAllByRole('button', { name: t('registryji.uredi') })[0]);
		const password = screen.getByLabelText(t('registryji.lozinka')) as HTMLInputElement;
		expect(password.type).toBe('password');
		expect(password.value).toBe('');
		expect(password.placeholder).toBe(t('registryji.lozinkaZadrzi'));

		await fireEvent.input(screen.getByLabelText(t('registryji.korisnik')), { target: { value: 'ana' } });
		await fireEvent.input(password, { target: { value: 'Tajna-Token-55' } });
		await fireEvent.click(screen.getByRole('button', { name: t('registryji.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(put.url).toBe('/api/registries/ghcr.io');
		expect(JSON.parse(put.body!)).toEqual({ username: 'ana', password: 'Tajna-Token-55', insecure: false });

		// jedna povratna informacija: toast, bez iste poruke na stranici
		const saved = t('registryji.spremljeno', { commit: 'abcdef1' });
		const { toasts, clearToasts } = await import('./toast.svelte');
		await waitFor(() => expect(toasts.list.map((x) => x.title)).toContain(saved));
		expect(screen.queryByText(saved)).toBeNull();
		clearToasts();
		expect(document.body.innerHTML).not.toContain('Tajna-Token-55');
	});

	it('insecure prikazuje upozorenje i šalje se bez vjerodajnica', async () => {
		const calls: Call[] = [];
		stubApi(calls, []);
		render(Registries);
		await fireEvent.click(await screen.findByRole('button', { name: t('registryji.dodaj') }));
		await fireEvent.input(screen.getByLabelText(t('registryji.host')), { target: { value: 'registry.lan:5000' } });
		await fireEvent.click(screen.getByLabelText(t('registryji.insecure')));
		expect(screen.getByText(t('registryji.insecureUpozorenje'))).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: t('registryji.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(put.url).toBe('/api/registries/registry.lan%3A5000');
		expect(JSON.parse(put.body!)).toEqual({ username: '', password: '', insecure: true });
	});

	it('insecure skriva vjerodajnice i ne šalje upisane', async () => {
		const calls: Call[] = [];
		stubApi(calls, [{ host: 'ghcr.io', insecure: false, hasCredentials: true }]);
		render(Registries);
		await fireEvent.click(await screen.findByRole('button', { name: t('registryji.dodaj') }));
		await fireEvent.input(screen.getByLabelText(t('registryji.host')), { target: { value: 'registry.lan' } });
		await fireEvent.input(screen.getByLabelText(t('registryji.korisnik')), { target: { value: 'ana' } });
		await fireEvent.input(screen.getByLabelText(t('registryji.lozinka')), { target: { value: 'Tajna-1' } });
		await fireEvent.click(screen.getByLabelText(t('registryji.insecure')));
		expect(screen.queryByLabelText(t('registryji.korisnik'))).toBeNull();
		expect(screen.queryByLabelText(t('registryji.lozinka'))).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: t('registryji.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(JSON.parse(calls.find((c) => c.method === 'PUT')!.body!)).toEqual({
			username: '',
			password: '',
			insecure: true
		});
	});

	it('insecure uz spremljene vjerodajnice traži da se prvo uklone', async () => {
		const calls: Call[] = [];
		stubApi(calls, [{ host: 'ghcr.io', insecure: false, hasCredentials: true }]);
		render(Registries);
		await fireEvent.click(await screen.findByRole('button', { name: t('registryji.uredi') }));
		await fireEvent.click(screen.getByLabelText(t('registryji.insecure')));
		expect(screen.getByText(t('registryji.insecureImaVjerodajnice'))).toBeTruthy();
		expect((screen.getByRole('button', { name: t('registryji.spremi') }) as HTMLButtonElement).disabled).toBe(
			true
		);
	});

	it('uklanjanje vjerodajnica ide kroz potvrdu i ostavlja registry', async () => {
		const calls: Call[] = [];
		stubApi(calls, [{ host: 'ghcr.io', insecure: false, hasCredentials: true }]);
		render(Registries);
		await fireEvent.click(await screen.findByRole('button', { name: t('registryji.ukloniVjerodajnice') }));
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('registryji.ukloniVjerodajnicePotvrdi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE')).toBe(true));
		expect(calls.find((c) => c.method === 'DELETE')!.url).toBe('/api/registries/ghcr.io/credentials');
		await screen.findByText(t('registryji.vjerodajniceUklonjene', { commit: 'abcdef1' }));
	});

	it('brisanje ide kroz potvrdu', async () => {
		const calls: Call[] = [];
		stubApi(calls, [{ host: 'ghcr.io', insecure: false, hasCredentials: true }]);
		render(Registries);
		await fireEvent.click(await screen.findByRole('button', { name: t('registryji.obrisi') }));
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('registryji.obrisiPotvrdi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE')).toBe(true));
		expect(calls.find((c) => c.method === 'DELETE')!.url).toBe('/api/registries/ghcr.io');
	});
});
