import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/services/demo'), params: { name: 'demo' } } }));

const { default: Page } = await import('../../routes/services/[name]/+page.svelte');
const { default: EnvEditor } = await import('./EnvEditor.svelte');
const { envRowsFrom } = await import('./env');

type Call = { method: string; url: string; body: unknown };

const DETAIL = {
	spec: { name: 'demo', node: 'edge' },
	compose: 'services: {}\n',
	env: [
		{ key: 'DB_HOST', value: 'db', secret: false, comment: '# baza' },
		{ key: 'DB_PASSWORD', value: null, secret: true, comment: null }
	],
	envFooter: '# kraj',
	head: 'h1'
};

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			if (url === '/api/services/demo' && method === 'GET') return json(DETAIL);
			if (url === '/api/services') return json([]);
			if (url === '/api/services/demo/env-history')
				return json({ DB_HOST: { time: '2026-11-01T10:00:00Z', author: 'ana' } });
			if (url === '/api/services/demo/env/reveal') return json({ value: 'Tajna-123' });
			if (method === 'PUT') return json({ commit: 'abc1234', applied: true, applyError: null });
			return json({});
		})
	);
	return calls;
}

async function openEnv() {
	render(Page);
	await fireEvent.click(await screen.findByRole('tab', { name: t('servis.karticaEnv') }));
}

const saves = (calls: Call[]) => calls.filter((c) => c.method === 'PUT');

afterEach(() => {
	vi.unstubAllGlobals();
	vi.useRealTimers();
});

/** Developer: `svc.env` bez `svc.secrets` (tajnu smije zamijeniti, ne i pročitati). */
function writeOnly(viewAs: string | null = null) {
	const perms = ['svc.view', 'svc.logs', 'svc.control', 'svc.deploy', 'svc.upgrade', 'svc.env', 'svc.backup'];
	session.me = {
		username: 'dev',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs,
		cluster: [],
		services: { demo: perms },
		anyService: perms,
		rbacInvalid: null
	};
}

describe('kartica .env', () => {
	it('stupac Promijenjeno, dodaj tajnu s generiranjem i spremanje s oznakom i komentarima', async () => {
		const calls = stub();
		await openEnv();
		expect(await screen.findByText(/ana/)).toBeInTheDocument();
		expect(calls.some((c) => c.url === '/api/services/demo/env-history')).toBe(true);

		await fireEvent.click(screen.getByRole('button', { name: t('servis.envDodajTajnu') }));
		const rows = screen.getAllByRole('row');
		const added = rows[rows.length - 1];
		await fireEvent.input(within(added).getByRole('textbox', { name: t('servis.envKljuc') }), {
			target: { value: 'SMTP_LOGIN' }
		});
		await fireEvent.click(within(added).getByRole('button', { name: t('servis.envGeneriraj') }));
		expect(within(added).getByText(t('servis.envNovo'))).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(saves(calls)).toHaveLength(1));
		const body = saves(calls)[0].body as { env: { key: string; value: string | null; secret: boolean }[]; envFooter: string };
		expect(body.envFooter).toBe('# kraj');
		expect(body.env[0]).toEqual({ key: 'DB_HOST', value: 'db', secret: false, comment: '# baza' });
		expect(body.env[1]).toEqual({ key: 'DB_PASSWORD', value: null, secret: true, comment: null });
		expect(body.env[2].key).toBe('SMTP_LOGIN');
		expect(body.env[2].secret).toBe(true);
		expect(body.env[2].value).toMatch(/^[A-Za-z0-9]{32}$/);
	});

	it('tekstni način prikazuje tajnu kao •••• i vraća se u tablicu bez gubitka', async () => {
		const calls = stub();
		await openEnv();
		await fireEvent.click(await screen.findByRole('button', { name: t('servis.envTekst') }));
		const text = screen.getByRole('textbox', { name: '.env' }) as HTMLTextAreaElement;
		expect(text.value).toBe('# baza\nDB_HOST=db\nDB_PASSWORD=••••\n# kraj\n');

		await fireEvent.input(text, { target: { value: '# baza\nDB_HOST=db2\nDB_PASSWORD=••••\nNOVI=1\nNOVI=2\n# kraj\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.envTablica') }));
		expect(screen.getByText(t('servis.envDupli', { kljucevi: 'NOVI' }))).toBeInTheDocument();
		expect(screen.getByRole('textbox', { name: '.env' })).toBeInTheDocument();

		await fireEvent.input(text, { target: { value: '# baza\nDB_HOST=db2\nDB_PASSWORD=••••\nNOVI=2\n# kraj\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(saves(calls)).toHaveLength(1));
		const body = saves(calls)[0].body as { env: unknown[] };
		expect(body.env).toEqual([
			{ key: 'DB_HOST', value: 'db2', secret: false, comment: '# baza' },
			{ key: 'DB_PASSWORD', value: null, secret: true, comment: null },
			{ key: 'NOVI', value: '2', secret: false, comment: null }
		]);
		// nakon spremanja tekst se piše iznova iz .env-a iz gita
		await waitFor(() =>
			expect((screen.getByRole('textbox', { name: '.env' }) as HTMLTextAreaElement).value).toBe(
				'# baza\nDB_HOST=db\nDB_PASSWORD=••••\n# kraj\n'
			)
		);
	});

	it('povijest koja se ne može pročitati je greška, ne „starije“', async () => {
		stub();
		const base = globalThis.fetch;
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init?: RequestInit) =>
				url === '/api/services/demo/env-history'
					? json({ error: 'Greška na kontroleru: .env.age se ne može dešifrirati' }, 500)
					: base(url, init)
			)
		);
		await openEnv();
		expect(await screen.findByText(/\.env\.age se ne može dešifrirati/)).toBeInTheDocument();
		expect(screen.queryByText(t('servis.envStarije'))).not.toBeInTheDocument();
		expect(screen.getAllByText(t('servis.envPovijestNepoznata')).length).toBeGreaterThan(0);
	});

	it('isprazni: skrivena tajna se izričito sprema kao prazna; prazno u tekstu zadržava staru', async () => {
		const calls = stub();
		await openEnv();
		await fireEvent.click(await screen.findByRole('button', { name: t('servis.envTekst') }));
		// opis tekstnog načina kaže da prazno KLJUČ= zadržava staru vrijednost i upućuje na „isprazni“
		expect(screen.getByText(t('servis.envTekstOpis'))).toBeInTheDocument();
		expect(t('servis.envTekstOpis')).toContain(t('servis.envIsprazni'));
		const text = screen.getByRole('textbox', { name: '.env' }) as HTMLTextAreaElement;
		await fireEvent.input(text, { target: { value: '# baza\nDB_HOST=db\nDB_PASSWORD=\n# kraj\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.envTablica') }));

		const row = screen.getByText('DB_PASSWORD').closest('tr')!;
		await fireEvent.click(within(row).getByRole('button', { name: t('servis.envIsprazni') }));
		expect(within(row).getByText(t('servis.envIspraznjena'))).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(saves(calls)).toHaveLength(1));
		const body = saves(calls)[0].body as { env: { key: string; value: string | null }[] };
		expect(body.env[1]).toEqual({ key: 'DB_PASSWORD', value: '', secret: true, comment: null });
	});

	it('writeOnlySecretKeepsValueWhenEmpty: bez svc.secrets „nova vrijednost“, prazno zadržava, nema „prikaži“', async () => {
		writeOnly();
		const calls = stub();
		await openEnv();
		const row = (await screen.findByText('DB_PASSWORD')).closest('tr')!;
		const input = within(row).getByLabelText('DB_PASSWORD') as HTMLInputElement;
		expect(input.type).toBe('password');
		expect(input.value).toBe('');
		expect(input.placeholder).toBe(t('servis.envNovaVrijednost'));
		expect(within(row).queryByRole('button', { name: t('servis.envPrikaziZa', { kljuc: 'DB_PASSWORD' }) })).toBeNull();
		expect(within(row).getByRole('button', { name: t('servis.envGeneriraj') })).toBeInTheDocument();

		await fireEvent.input(screen.getByLabelText('DB_HOST'), { target: { value: 'db2' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(saves(calls)).toHaveLength(1));
		expect((saves(calls)[0].body as { env: unknown[] }).env[1]).toEqual({
			key: 'DB_PASSWORD',
			value: null,
			secret: true,
			comment: null
		});
		expect(calls.some((c) => c.url.endsWith('/env/reveal'))).toBe(false);
	});

	it('bez svc.secrets nova vrijednost tajne zamjenjuje staru', async () => {
		writeOnly();
		const calls = stub();
		await openEnv();
		const row = (await screen.findByText('DB_PASSWORD')).closest('tr')!;
		await fireEvent.input(within(row).getByLabelText('DB_PASSWORD'), { target: { value: 'Nova-1' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(saves(calls)).toHaveLength(1));
		expect((saves(calls)[0].body as { env: unknown[] }).env[1]).toEqual({
			key: 'DB_PASSWORD',
			value: 'Nova-1',
			secret: true,
			comment: null
		});
	});

	it('textModeHiddenSecretSentAsNull: bez svc.secrets tajna je „KLJUČ=“ s oznakom i šalje se kao null', async () => {
		writeOnly();
		const calls = stub();
		await openEnv();
		await fireEvent.click(await screen.findByRole('button', { name: t('servis.envTekst') }));
		const text = screen.getByRole('textbox', { name: '.env' }) as HTMLTextAreaElement;
		const mark = t('servis.envTajnaSkrivenaOznaka');
		expect(text.value).toBe(`# baza\nDB_HOST=db\n${mark}\nDB_PASSWORD=\n# kraj\n`);
		expect(text.value).not.toContain('••••');
		expect(screen.getByText(t('servis.envTekstOpisBezCitanja'))).toBeInTheDocument();

		await fireEvent.input(text, { target: { value: `# baza\nDB_HOST=db2\n${mark}\nDB_PASSWORD=\n# kraj\n` } });
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(saves(calls)).toHaveLength(1));
		expect((saves(calls)[0].body as { env: unknown[] }).env).toEqual([
			{ key: 'DB_HOST', value: 'db2', secret: false, comment: '# baza' },
			{ key: 'DB_PASSWORD', value: null, secret: true, comment: null }
		]);
	});

	it('prikaži uz svc.secrets: POST reveal, vrijednost 30 s, zatim skrivena; nikad u „prikaži kao“', async () => {
		vi.useFakeTimers({ shouldAdvanceTime: true });
		const calls = stub();
		await openEnv();
		const row = (await screen.findByText('DB_PASSWORD')).closest('tr')!;
		await fireEvent.click(within(row).getByRole('button', { name: t('servis.envPrikaziZa', { kljuc: 'DB_PASSWORD' }) }));
		expect(await within(row).findByText('Tajna-123')).toBeInTheDocument();
		expect(calls.find((c) => c.url === '/api/services/demo/env/reveal')).toMatchObject({
			method: 'POST',
			body: { key: 'DB_PASSWORD' }
		});
		// prikaz ne mijenja vrijednost u obrascu (spremanje i dalje zadržava staru)
		expect((within(row).getByLabelText('DB_PASSWORD') as HTMLInputElement).value).toBe('');
		await vi.advanceTimersByTimeAsync(30_000);
		await waitFor(() => expect(within(row).queryByText('Tajna-123')).toBeNull());
		vi.useRealTimers();

		writeOnly('ana');
		session.me!.services.demo.push('svc.secrets');
		const again = (await screen.findByText('DB_PASSWORD')).closest('tr')!;
		await waitFor(() =>
			expect(within(again).queryByRole('button', { name: t('servis.envPrikaziZa', { kljuc: 'DB_PASSWORD' }) })).toBeNull()
		);
	});

	it('revealDroppedAfterServiceSwitch: odgovor za prethodni servis se ne prikazuje', async () => {
		let resolve: (r: Response) => void = () => {};
		vi.stubGlobal(
			'fetch',
			vi.fn((url: string) =>
				url.endsWith('/env/reveal')
					? new Promise<Response>((r) => (resolve = r))
					: Promise.resolve(json({}))
			)
		);
		const env = [{ key: 'DB_PASSWORD', value: null, secret: true, comment: null }];
		const props = {
			service: 'demo',
			node: 'edge',
			head: 'h1',
			loaded: env,
			rows: envRowsFrom(env),
			footer: null,
			message: '',
			busy: false,
			onsave: () => {}
		};
		const { rerender } = render(EnvEditor, props);
		await fireEvent.click(screen.getByRole('button', { name: t('servis.envPrikaziZa', { kljuc: 'DB_PASSWORD' }) }));
		// korisnik prelazi na drugi servis s istim ključem prije odgovora
		await rerender({ ...props, service: 'drugi', rows: envRowsFrom(env) });
		resolve(json({ value: 'Tajna-demo' }));
		await new Promise((r) => setTimeout(r, 20));
		expect(screen.queryByText('Tajna-demo')).toBeNull();
	});

	it('revealWithoutEnvPerm: svc.secrets bez svc.env može prikazati tajnu (izvan zaključanog obrasca)', async () => {
		const perms = ['svc.view', 'svc.secrets'];
		session.me = { ...session.me!, cluster: [], services: { demo: perms }, anyService: perms };
		const calls = stub();
		await openEnv();
		const list = await screen.findByRole('region', { name: t('servis.envTajneCitanje') });
		const show = within(list).getByRole('button', { name: t('servis.envPrikaziZa', { kljuc: 'DB_PASSWORD' }) });
		expect(show).not.toBeDisabled();
		await fireEvent.click(show);
		expect(await within(list).findByText('Tajna-123')).toBeInTheDocument();
		expect(calls.some((c) => c.url === '/api/services/demo/env/reveal')).toBe(true);
		// obrazac ostaje zaključan
		expect(screen.getByLabelText('DB_HOST')).toBeDisabled();
	});

	it('uvoz zalijepljenog .env pokazuje pregled prije primjene', async () => {
		stub();
		await openEnv();
		await fireEvent.click(await screen.findByRole('button', { name: t('servis.envUvoz') }));
		await fireEvent.input(screen.getByRole('textbox', { name: t('servis.envUvozTekst') }), {
			target: { value: 'export DB_HOST="db2"\r\nTZ=UTC\r\nTZ=Europe/Zagreb\r\nsmece\r\n' }
		});
		await fireEvent.click(screen.getByRole('button', { name: t('servis.envUvozPregled') }));
		const preview = screen.getByRole('region', { name: t('servis.envUvozPregled') });
		expect(within(preview).getByText(t('servis.envUvozNovi'))).toBeInTheDocument();
		expect(within(preview).getAllByText('TZ')).toHaveLength(2);
		expect(within(preview).getByText('DB_HOST')).toBeInTheDocument();
		expect(within(preview).getByText(/red 4/)).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('servis.envUvozPrimijeni') }));
		expect(screen.getByDisplayValue('db2')).toBeInTheDocument();
		expect(screen.getByDisplayValue('Europe/Zagreb')).toBeInTheDocument();
	});
});
