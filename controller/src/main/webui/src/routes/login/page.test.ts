import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { goto } from '$app/navigation';
import { TRANSLATIONS_GUIDE } from '#lib/i18n/languages.ts';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string; body: unknown };

/** Lažni kontroler: odgovori redom po putanji. */
function stub(responses: Record<string, Response[]>) {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			// GET /api/public (jezik, način postavljanja) pri svakom otvaranju stranice, ne bilježi se
			if (url === '/api/public' && !responses[url]?.length) {
				return new Response(JSON.stringify({ setupRequired: false, defaultLanguage: 'hr' }), { status: 200 });
			}
			calls.push({ method: init?.method ?? 'GET', url, body: init?.body ? JSON.parse(String(init.body)) : null });
			const next = responses[url]?.shift();
			return next ?? new Response(JSON.stringify({ error: 'neočekivan poziv' }), { status: 500 });
		})
	);
	return calls;
}

const json = (body: unknown, status = 200, headers: Record<string, string> = {}) =>
	new Response(JSON.stringify(body), { status, headers });
const noContent = () => new Response(null, { status: 204 });

async function password(user = 'admin', pw = 'tajna-lozinka-123') {
	await fireEvent.input(screen.getByLabelText(t('prijava.korisnik')), { target: { value: user } });
	await fireEvent.input(screen.getByLabelText(t('prijava.lozinka')), { target: { value: pw } });
	await fireEvent.click(screen.getByRole('button', { name: t('prijava.gumb') }));
}

afterEach(() => {
	vi.unstubAllGlobals();
	vi.mocked(goto).mockClear();
});

describe('prijava', () => {
	it('setupRequiredGoesToSetup', async () => {
		stub({ '/api/public': [json({ setupRequired: true, defaultLanguage: 'hr' })] });
		render(Page);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/setup'));
	});

	it('loginTotpFlow', async () => {
		const calls = stub({
			'/api/auth/login': [json({ step: 'totp', ticket: 'k1' })],
			'/api/auth/totp': [noContent()]
		});
		render(Page);
		await password();

		const code = await screen.findByLabelText(t('prijava.totp'));
		expect(goto).not.toHaveBeenCalled();
		// polja lozinke više nema: drugi korak traži samo kod
		expect(screen.queryByLabelText(t('prijava.lozinka'))).toBeNull();
		await fireEvent.input(code, { target: { value: '123456' } });
		await fireEvent.click(screen.getByRole('button', { name: t('prijava.potvrdi') }));

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/'));
		expect(calls.map((c) => c.url)).toEqual(['/api/auth/login', '/api/auth/totp']);
		expect(calls[0].body).toEqual({ username: 'admin', password: 'tajna-lozinka-123' });
		expect(calls[1].body).toEqual({ ticket: 'k1', code: '123456' });
	});

	it('pogrešan kod ostaje na koraku TOTP s porukom kontrolera', async () => {
		stub({
			'/api/auth/login': [json({ step: 'totp', ticket: 'k1' })],
			'/api/auth/totp': [json({ error: 'Neispravan kod' }, 401)]
		});
		render(Page);
		await password();
		await fireEvent.input(await screen.findByLabelText(t('prijava.totp')), { target: { value: '000000' } });
		await fireEvent.click(screen.getByRole('button', { name: t('prijava.potvrdi') }));
		expect(await screen.findByRole('alert')).toHaveTextContent('Neispravan kod');
		expect(screen.getByLabelText(t('prijava.totp'))).toBeInTheDocument();
		expect(goto).not.toHaveBeenCalled();
	});

	it('loginEnrollShowsSecret', async () => {
		const uri = 'otpauth://totp/spaas:admin?secret=JBSWY3DPEHPK3PXP&issuer=spaas';
		const calls = stub({
			'/api/auth/login': [json({ step: 'enroll', ticket: 'k2', secret: 'JBSWY3DPEHPK3PXP', uri })],
			'/api/auth/totp/enroll': [noContent()]
		});
		render(Page);
		await password();

		expect(await screen.findByText('JBSWY3DPEHPK3PXP')).toBeInTheDocument();
		// QR kod iz uri-ja (SVG) za aplikaciju
		const qr = screen.getByRole('img', { name: t('prijava.upisQr') });
		expect(qr.querySelector('svg, path, rect')).not.toBeNull();
		await fireEvent.input(screen.getByLabelText(t('prijava.prviKod')), { target: { value: '654321' } });
		await fireEvent.click(screen.getByRole('button', { name: t('prijava.upisGumb') }));

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/'));
		expect(calls[1]).toMatchObject({ url: '/api/auth/totp/enroll', body: { ticket: 'k2', code: '654321' } });
	});

	it('429 kaže za koliko minuta, 503 daje poruku LDAP-a', async () => {
		stub({
			'/api/auth/login': [
				json({ error: 'Previše neuspjelih pokušaja, pokušaj kasnije' }, 429, { 'Retry-After': '90' }),
				json({ error: 'LDAP nije dostupan; lokalni računi (breakglass) rade' }, 503)
			]
		});
		render(Page);
		await password('ana');
		expect(await screen.findByRole('alert')).toHaveTextContent(t('prijava.previse', { min: 2 }));
		await fireEvent.click(screen.getByRole('button', { name: t('prijava.gumb') }));
		await waitFor(() =>
			expect(screen.getByRole('alert')).toHaveTextContent('LDAP nije dostupan; lokalni računi (breakglass) rade')
		);
	});

	it('podnožje: breakglass radi uvijek', () => {
		stub({});
		render(Page);
		expect(screen.getByText(/LDAP ne radi\?/)).toHaveTextContent('LDAP ne radi? Lokalni račun breakglass radi uvijek.');
	});

	it('loginLanguage: bez izbora i jezika preglednika zadani jezik klastera; izbor se pamti u pregledniku', async () => {
		Object.defineProperty(navigator, 'languages', { value: ['sv-SE'], configurable: true });
		try {
			const calls = stub({ '/api/public': [json({ setupRequired: false, defaultLanguage: 'de' })] });
			render(Page);
			const select = screen.getByLabelText(t('jezik.oznaka')) as HTMLSelectElement;
			await waitFor(() => expect(document.documentElement.lang).toBe('de'));
			expect(select.value).toBe('de');
			expect(calls.map((c) => c.url)).toEqual(['/api/public']);
			// strojni prijevod: oznaka beta i poveznica na upute za ispravke
			expect(screen.getByText(t('jezik.strojni')).closest('a')).toHaveAttribute('href', TRANSLATIONS_GUIDE);
			// automatski izabran jezik se ne pamti kao izbor
			expect(localStorage.getItem('spaas-lang')).toBeNull();

			await fireEvent.change(select, { target: { value: 'ar' } });
			await waitFor(() => expect(document.documentElement.dir).toBe('rtl'));
			expect(localStorage.getItem('spaas-lang')).toBe('ar');
		} finally {
			Object.defineProperty(navigator, 'languages', { value: ['hr-HR'], configurable: true });
			const { setLang } = await import('#lib/i18n/locale.svelte.ts');
			await setLang('hr');
		}
	});

	it('loginLanguage: nedostupan /api/public daje hrvatski', async () => {
		Object.defineProperty(navigator, 'languages', { value: ['sv-SE'], configurable: true });
		try {
			stub({});
			render(Page);
			await waitFor(() => expect(document.documentElement.lang).toBe('hr'));
			expect((screen.getByLabelText(t('jezik.oznaka')) as HTMLSelectElement).value).toBe('hr');
			expect(screen.queryByText(t('jezik.strojni'))).toBeNull();
		} finally {
			Object.defineProperty(navigator, 'languages', { value: ['hr-HR'], configurable: true });
		}
	});
});
