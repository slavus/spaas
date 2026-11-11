import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/services/demo'), params: { name: 'demo' } } }));

const { default: Page } = await import('../../routes/services/[name]/+page.svelte');

type Call = { method: string; url: string; body: unknown };

const COMPOSE = 'services:\n  web:\n    image: nginx\n';

const DETAIL = {
	spec: { name: 'demo', node: 'edge', domain: 'demo.test.local', expose: { container: 'web', port: 80 } },
	compose: COMPOSE,
	env: [],
	head: 'h1',
	caddySnippet: '@demo host demo.test.local\nhandle @demo {\n\treverse_proxy web:80\n}\n',
	diskTree: ['compose.yml', 'app.yml', '.env', '_data/web'],
	lastBackup: null,
	drift: null,
	appYml: 'name: demo\nnode: edge\n'
};

const SUMMARY = {
	name: 'demo',
	node: 'edge',
	domain: 'demo.test.local',
	state: 'ok',
	attention: [],
	containers: [
		{ name: 'web', image: 'nginx', backup: 'files', detected: 'files', cpus: 0.5, memoryMb: 256 },
		{ name: 'db', image: 'postgres:16', backup: 'postgres', detected: 'postgres', cpus: null, memoryMb: null }
	]
};

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(detail: unknown, route?: (method: string, url: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			const r = route?.(method, url);
			if (r) return r;
			if (url === '/api/services/demo' && method === 'GET') return json(detail);
			if (url === '/api/services') return json([SUMMARY]);
			if (url === '/api/services/demo/containers') return json([]);
			if (method === 'PUT') return json({ commit: 'abc1234', applied: true, applyError: null });
			return json({});
		})
	);
	return calls;
}

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

describe('pregled servisa', () => {
	it('prikazuje Caddy rutu, stablo na disku, uloge i limite', async () => {
		stub(DETAIL);
		render(Page);
		expect(await screen.findByText(/reverse_proxy web:80/)).toBeInTheDocument();
		for (const p of ['compose.yml', 'app.yml', '.env', '_data/web']) {
			expect(screen.getByText(p, { selector: 'code' })).toBeInTheDocument();
		}
		expect(screen.getByText(t('servis.uloga.app'))).toBeInTheDocument();
		expect(screen.getByText(t('servis.uloga.db'))).toBeInTheDocument();
		expect(screen.getByText(/0,5 CPU/)).toBeInTheDocument();
		expect(screen.getByText(/256 MB/)).toBeInTheDocument();
		expect(screen.getByRole('link', { name: 'edge' })).toHaveAttribute('href', '/nodes/edge');
	});

	it('bez rute (bez domene) ne prikazuje Caddy karticu', async () => {
		stub({ ...DETAIL, caddySnippet: null });
		render(Page);
		await screen.findByText('_data/web');
		expect(screen.queryByText(/reverse_proxy/)).toBeNull();
	});

	it('neuspjeli backup: poruka greške i poveznica na karticu Backup', async () => {
		stub({ ...DETAIL, lastBackup: { status: 'failed', error: 'restic: disk pun', ts: '2026-11-09T01:00:00Z' } });
		render(Page);
		expect(await screen.findByText(/restic: disk pun/)).toBeInTheDocument();
		expect(screen.getByRole('link', { name: t('backupBanner.otvori') })).toHaveAttribute(
			'href',
			'?tab=backup'
		);
	});

	it('poveznica bannera otvara karticu Backup i kad adresa već ima ?tab=backup', async () => {
		// sadržaj kartice Backup nije predmet testa: njezini upiti ne uspijevaju
		stub({ ...DETAIL, lastBackup: { status: 'failed', error: 'restic: disk pun', ts: '2026-11-09T01:00:00Z' } }, (m, u) =>
			u.includes('backup') ? json({ error: 'nije u testu' }, 503) : undefined
		);
		render(Page);
		await screen.findByText(/restic: disk pun/);
		expect(screen.getByRole('tab', { name: t('backup.kartica') })).toHaveAttribute('aria-selected', 'false');
		await fireEvent.click(screen.getByRole('link', { name: t('backupBanner.otvori') }));
		expect(screen.getByRole('tab', { name: t('backup.kartica') })).toHaveAttribute('aria-selected', 'true');
	});

	it('servis bez domene je u zaglavlju interni', async () => {
		stub({ ...DETAIL, spec: { ...DETAIL.spec, domain: null, expose: null }, caddySnippet: null });
		render(Page);
		await screen.findByText('_data/web');
		expect(screen.getByText(t('servis.metaInterni'))).toBeInTheDocument();
	});

	it('uspješan backup ne prikazuje banner', async () => {
		stub({ ...DETAIL, lastBackup: { status: 'ok', error: null, ts: '2026-11-09T01:00:00Z' } });
		render(Page);
		await screen.findByText('_data/web');
		expect(screen.queryByText(t('backupBanner.naslov'))).toBeNull();
	});
});

describe('Primijeni samo commitanog servisa', () => {
	it('greška Caddyja nakon primjene servisa vidi se uz poruku', async () => {
		stub({ ...DETAIL, drift: null, unappliedCommit: 'abc1234def5678' }, (m, u) =>
			m === 'POST' && u === '/api/drift/service/demo/overwrite'
				? json({ applyError: 'NOT_TAKEN_OVER: Caddy nije preuzet' })
				: undefined
		);
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('nijePrimijenjen.primijeni') }));
		expect(
			await screen.findByText(t('nijePrimijenjen.primijenjenoCaddyCeka', { greska: 'NOT_TAKEN_OVER: Caddy nije preuzet' }))
		).toBeInTheDocument();
	});
});

describe('drift banner', () => {
	const drifted = { ...DETAIL, drift: { diff: '-image: nginx:1\n+image: nginx:2' } };

	it('driftBannerActionsCallDriftApi', async () => {
		const calls = stub(drifted);
		render(Page);
		expect(await screen.findByText(/\+image: nginx:2/)).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.prihvati') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/drift/service/demo/accept')).toBe(true));
		const accept = calls.find((c) => c.url === '/api/drift/service/demo/accept');
		expect(accept?.method).toBe('POST');
		expect(accept?.body).toEqual({ files: [], revertUnapplied: false });

		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.pregazi') }));
		// pregazi je razorno: tek nakon potvrde
		expect(calls.some((c) => c.url === '/api/drift/service/demo/overwrite')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.pregaziDa') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/drift/service/demo/overwrite')).toBe(true));
	});

	it('bannerAcceptsSelectedFiles: kvačice po datoteci, zadano sve, tajni ključevi bez vrijednosti', async () => {
		const calls = stub({
			...DETAIL,
			drift: {
				diff: '=== compose.yml ===\n-image: nginx:1\n+image: nginx:2\n=== .env ===\n~ DB_PASSWORD (tajna)\n+ MODE\n',
				files: ['compose.yml', '.env'],
				acceptBlocked: null
			}
		});
		render(Page);
		const compose = await screen.findByRole('checkbox', { name: 'compose.yml' });
		const env = screen.getByRole('checkbox', { name: '.env' });
		expect(compose).toBeChecked();
		expect(env).toBeChecked();
		expect(screen.getByText(t('driftBanner.tajne', { kljucevi: 'DB_PASSWORD' }))).toBeInTheDocument();

		// bez ijedne datoteke nema prihvaćanja
		await fireEvent.click(compose);
		await fireEvent.click(env);
		expect(screen.getByRole('button', { name: t('driftBanner.prihvati') })).toBeDisabled();
		await fireEvent.click(env);

		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.prihvati') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/drift/service/demo/accept')).toBe(true));
		expect(calls.find((c) => c.url === '/api/drift/service/demo/accept')?.body).toEqual({
			files: ['.env'],
			revertUnapplied: false
		});
	});

	it('missingEnvNeedsConfirm: .env koji na nodeu nedostaje prihvaća se tek uz potvrdu', async () => {
		const calls = stub({
			...DETAIL,
			drift: { diff: '=== .env ===\ndatoteka nedostaje na nodeu\n', files: ['.env'], acceptBlocked: null }
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('driftBanner.prihvati') }));
		expect(screen.getByRole('alertdialog')).toHaveTextContent(t('driftBanner.envNedostaje', { ime: 'demo' }));
		expect(calls.some((c) => c.url === '/api/drift/service/demo/accept')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.envNedostajeDa') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/drift/service/demo/accept')).toBe(true));
		expect(calls.find((c) => c.url === '/api/drift/service/demo/accept')?.body).toEqual({
			files: [],
			revertUnapplied: false,
			acceptMissingEnv: true
		});
	});

	it('drift koji se ne može prihvatiti: razlog i onemogućeno prihvaćanje', async () => {
		stub({ ...DETAIL, drift: { diff: '-a\n+b\n', files: ['compose.yml'], acceptBlocked: 'generirana datoteka' } });
		render(Page);
		expect(
			await screen.findByText(t('driftBanner.nijeMoguce', { razlog: 'generirana datoteka' }))
		).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('driftBanner.prihvati') })).toBeDisabled();
		expect(screen.getByRole('button', { name: t('driftBanner.pregazi') })).toBeEnabled();
	});

	it('samo commitano: „commitano, nije primijenjeno“, glavna akcija je Primijeni, prihvaćanje traži potvrdu', async () => {
		const unapplied = { ...drifted, unappliedCommit: 'abc1234def5678' };
		const calls = stub(unapplied);
		render(Page);
		expect(await screen.findByText(t('nijePrimijenjen.naslov', { commit: 'abc1234' }))).toBeInTheDocument();
		// nije običan drift banner (prihvaćanje bi tiho poništilo commit)
		expect(screen.queryByText(t('driftBanner.naslov'))).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: t('nijePrimijenjen.primijeni') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/drift/service/demo/overwrite')).toBe(true));

		// servis je primijenjen, a Caddyfile čeka: poruka to kaže
		await screen.findByText(t('nijePrimijenjen.primijenjeno'));

		await fireEvent.click(screen.getByRole('button', { name: t('nijePrimijenjen.vrati') }));
		expect(calls.some((c) => c.url.startsWith('/api/drift/service/demo/accept'))).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('nijePrimijenjen.vratiDa') }));
		await waitFor(() =>
			expect(
				calls.some(
					(c) =>
						c.url === '/api/drift/service/demo/accept' &&
						(c.body as { revertUnapplied?: boolean })?.revertUnapplied === true
				)
			).toBe(true)
		);
	});

	it('bez drifta nema bannera', async () => {
		stub(DETAIL);
		render(Page);
		await screen.findByText('_data/web');
		expect(screen.queryByRole('button', { name: t('driftBanner.prihvati') })).toBeNull();
	});
});

describe('kartica Nadogradnja na detalju', () => {
	it('između .env i Backupa; zauzet servis ima oznaku u zaglavlju i napomenu', async () => {
		stub({ ...DETAIL, busy: 'nadogradnja u tijeku', activeJob: null });
		render(Page);
		await screen.findByText('_data/web');
		const names = screen.getAllByRole('tab').map((x) => x.textContent?.trim());
		expect(names.indexOf(t('nadogradnja.kartica'))).toBe(names.indexOf(t('servis.karticaEnv')) + 1);
		expect(names.indexOf(t('backup.kartica'))).toBe(names.indexOf(t('nadogradnja.kartica')) + 1);
		expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('nadogradnja u tijeku');
		expect(screen.getByText(t('nadogradnja.zauzet', { razlog: 'nadogradnja u tijeku' }))).toBeInTheDocument();
	});
});

describe('Compose kartica', () => {
	async function openCompose() {
		render(Page);
		await fireEvent.click(await screen.findByRole('tab', { name: t('servis.karticaCompose') }));
		await fireEvent.input(document.querySelector('textarea.ed')!, {
			target: { value: COMPOSE + '    restart: always\n' }
		});
	}

	const puts = (calls: Call[]) => calls.filter((c) => c.method === 'PUT');

	it('prikazuje app.yml samo za čitanje', async () => {
		stub(DETAIL);
		await openCompose();
		const ro = screen.getByLabelText('app.yml') as HTMLTextAreaElement;
		expect(ro.readOnly).toBe(true);
		expect(ro.value).toBe(DETAIL.appYml);
	});

	it('commitOnlySendsApplyFalse', async () => {
		const calls = stub(DETAIL);
		await openCompose();
		await fireEvent.click(screen.getByLabelText(t('servis.samoCommitaj')));
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremiSamoCommit') }));
		await waitFor(() => expect(puts(calls)).toHaveLength(1));
		expect((puts(calls)[0].body as { apply: boolean }).apply).toBe(false);
	});

	it('bez kvačice sprema s primjenom', async () => {
		const calls = stub(DETAIL);
		await openCompose();
		await fireEvent.click(screen.getByRole('button', { name: t('servis.spremi') }));
		await waitFor(() => expect(puts(calls)).toHaveLength(1));
		expect((puts(calls)[0].body as { apply: boolean }).apply).toBe(true);
	});
});

describe('Backup sada u zaglavlju', () => {
	it('backupNowInHeader', async () => {
		const calls = stub(DETAIL, (m, u) => (m === 'POST' && u.endsWith('/backups/run') ? json({ jobId: 'j7' }) : undefined));
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('backup.sada') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j7'));
		expect(calls.some((c) => c.method === 'POST' && c.url === '/api/services/demo/backups/run')).toBe(true);
	});

	it('zauzet node: poruka kontrolera, bez prelaska na posao', async () => {
		stub(DETAIL, (m, u) =>
			m === 'POST' && u.endsWith('/backups/run')
				? json({ code: 'NODE_BUSY', error: 'Na nodeu edge već radi: restart noda', holder: 'restart noda' }, 409)
				: undefined
		);
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('backup.sada') }));
		expect(await screen.findByText(/Na nodeu edge već radi/)).toBeInTheDocument();
		expect(goto).not.toHaveBeenCalled();
	});

	it('preuzet servis nema Backup sada', async () => {
		stub({
			...DETAIL,
			spec: {
				name: 'demo',
				node: 'edge',
				adoption: { state: 'unmanaged', sourceDir: '/opt/demo', project: 'p', composeFiles: ['compose.yml'], originalPorts: [] }
			},
			sources: {}
		});
		render(Page);
		await screen.findByText(t('preuzet.nijeUskladen'));
		expect(screen.queryByRole('button', { name: t('backup.sada') })).toBeNull();
	});
});
