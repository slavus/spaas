import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: UpgradeTab } = await import('./UpgradeTab.svelte');
const { attentionTab, fromTagOfJob, pgMajorAttention, upgradeAttention } = await import('../upgrade');

type Call = { method: string; url: string; body: unknown };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

const DETAIL = {
	spec: { name: 'demo', node: 'n1', domain: null },
	compose: 'services:\n  db:\n    image: postgres:16-alpine\n',
	env: [],
	head: 'h1',
	busy: null,
	activeJob: null
};

const OPTIONS = {
	refreshing: false,
	containers: [
		{
			container: 'web',
			image: 'nginx:1.27',
			currentTag: '1.27',
			newer: [],
			error: null,
			checkedAt: new Date(Date.now() - 10 * 60_000).toISOString(),
			postgres: false
		},
		{
			container: 'db',
			image: 'postgres:16-alpine',
			currentTag: '16-alpine',
			newer: [
				{ tag: '16.4-alpine', kind: 'MINOR' },
				{ tag: '17-alpine', kind: 'MAJOR' }
			],
			error: 'HTTP 503',
			checkedAt: new Date(Date.now() - 2 * 3600_000).toISOString(),
			postgres: true
		}
	]
};

function plan(req: { container: string; tag: string; backupBefore: boolean }) {
	const pg = req.container === 'db' && req.tag.startsWith('17');
	return {
		service: 'demo',
		container: req.container,
		fromImage: 'postgres:16-alpine',
		toImage: `postgres:${req.tag}`,
		backupBefore: req.backupBefore || pg,
		backupForced: pg,
		pgMajor: pg,
		steps: [`KORAK-SA-SERVERA ${req.tag}`, 'git commit i push'],
		composeDiff: `--- a\n+++ b\n-    image: postgres:16-alpine\n+    image: postgres:${req.tag} # SERVER`,
		warnings: pg ? [{ code: 'PG_MAJOR', container: 'db', message: 'serverska poruka pg' }] : [],
		downtimeMinutes: pg ? 6 : null
	};
}

function stub(route?: (method: string, url: string, body: unknown) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			const body = init?.body ? JSON.parse(String(init.body)) : undefined;
			calls.push({ method, url, body });
			const r = route?.(method, url, body);
			if (r) return r;
			if (url === '/api/services/demo/upgrades') return json(OPTIONS);
			if (url === '/api/services/demo/upgrade/plan') return json(plan(body));
			return json({});
		})
	);
	return calls;
}

function renderTab(props: Record<string, unknown> = {}) {
	const onchanged = vi.fn();
	render(UpgradeTab, {
		service: 'demo',
		detail: DETAIL,
		hint: { container: 'db', tag: '17-alpine', kind: 'MAJOR' },
		attention: [],
		backupMode: 'full-stop',
		onchanged,
		debounceMs: 5,
		pollMs: 5,
		...props
	});
	return onchanged;
}

const planCalls = (calls: Call[]) => calls.filter((c) => c.url === '/api/services/demo/upgrade/plan');

afterEach(() => vi.unstubAllGlobals());

describe('kartica Nadogradnja', () => {
	it('newestPreselectedAndMarked', async () => {
		stub();
		renderTab();
		const tag = (await screen.findByLabelText(t('nadogradnja.novaVerzija'))) as HTMLSelectElement;
		await waitFor(() => expect(tag.value).toBe('17-alpine'));
		expect(within(tag).getByRole('option', { name: /17-alpine\s+\(najnovija\)/ })).toBeInTheDocument();
		expect(within(tag).getByRole('option', { name: '16.4-alpine' })).toBeInTheDocument();
		// kontejner s novijim tagovima je označen
		const ctr = screen.getByLabelText(t('nadogradnja.kontejner')) as HTMLSelectElement;
		expect(ctr.value).toBe('db');
		expect(within(ctr).getByRole('option', { name: /db: postgres:16-alpine\s+\(ima novije\)/ })).toBeInTheDocument();
		expect(within(ctr).getByRole('option', { name: 'web: nginx:1.27' })).toBeInTheDocument();
		// greška registryja: tagovi su zadnji poznati, uz vrijeme zadnje provjere
		expect(screen.getByText(/registry nedostupan: HTTP 503, zadnja provjera prije 2 h/)).toBeInTheDocument();
	});

	it('noCandidatesDisablesButton', async () => {
		const calls = stub();
		renderTab();
		const ctr = (await screen.findByLabelText(t('nadogradnja.kontejner'))) as HTMLSelectElement;
		await fireEvent.change(ctr, { target: { value: 'web' } });
		const tag = screen.getByLabelText(t('nadogradnja.novaVerzija')) as HTMLSelectElement;
		await waitFor(() => expect(within(tag).getByRole('option', { name: t('nadogradnja.nemaNovijih') })).toBeInTheDocument());
		expect(screen.getByRole('button', { name: t('nadogradnja.pokreni') })).toBeDisabled();
		expect(screen.getByText(/zadnja provjera registryja prije 10 min/)).toBeInTheDocument();
		// bez taga nema ni pregleda s kontrolera
		await new Promise((r) => setTimeout(r, 30));
		expect(planCalls(calls).every((c) => (c.body as { container: string }).container === 'db')).toBe(true);
	});

	it('pgMajorLocksBackupAndShowsEstimate', async () => {
		stub();
		renderTab();
		const box = (await screen.findByRole('checkbox', { name: t('nadogradnja.backupKvacica') })) as HTMLInputElement;
		await waitFor(() => expect(box).toBeDisabled());
		expect(box).toBeChecked();
		expect(screen.getByText(t('nadogradnja.backupObavezan'))).toBeInTheDocument();
		expect(screen.getByText(/cijeli servis, full-stop/)).toBeInTheDocument();
		const note = screen.getByText(/Postgres 16 na 17 je nova glavna verzija/);
		expect(note).toHaveTextContent('Stari direktorij ostaje 7 dana');
		expect(note).toHaveTextContent('procjena 6 min');
		// poruka PG_MAJOR s kontrolera se ne ponavlja uz tekst iz mockupa
		expect(screen.queryByText('serverska poruka pg')).toBeNull();
		// manja verzija: backup se može isključiti, nema upozorenja
		await fireEvent.change(screen.getByLabelText(t('nadogradnja.novaVerzija')), { target: { value: '16.4-alpine' } });
		await waitFor(() => expect(box).not.toBeDisabled());
		expect(screen.queryByText(/nova glavna verzija/)).toBeNull();
	});

	it('stepsAndDiffComeFromServer', async () => {
		const calls = stub();
		renderTab({ debounceMs: 40 });
		await screen.findByText('KORAK-SA-SERVERA 17-alpine');
		expect(screen.getByText(/postgres:17-alpine # SERVER/)).toBeInTheDocument();
		const before = planCalls(calls).length;
		const tag = screen.getByLabelText(t('nadogradnja.novaVerzija'));
		// brze promjene: jedan zahtjev za zadnji odabir (debounce)
		await fireEvent.change(tag, { target: { value: '16.4-alpine' } });
		await fireEvent.change(tag, { target: { value: '17-alpine' } });
		await fireEvent.change(tag, { target: { value: '16.4-alpine' } });
		await screen.findByText('KORAK-SA-SERVERA 16.4-alpine');
		const after = planCalls(calls).slice(before);
		expect(after).toHaveLength(1);
		expect(after[0].body).toEqual({ container: 'db', tag: '16.4-alpine', backupBefore: true });
		expect(screen.getByText(/postgres:16.4-alpine # SERVER/)).toBeInTheDocument();
	});

	it('runningJobShowsSteps', async () => {
		const calls = stub((method, url) => {
			if (url === '/api/jobs/j1')
				return json({
					id: 'j1',
					title: 'Nadogradnja demo (db: 16-alpine na 17-alpine)',
					status: 'running',
					steps: [
						{ name: 'Backup prije nadogradnje', status: 'ok', detail: null },
						{ name: 'Pull imagea', status: 'running', detail: null }
					],
					log: '',
					startedAt: '2026-11-10T10:00:00Z',
					finishedAt: null
				});
			return undefined;
		});
		renderTab({ detail: { ...DETAIL, busy: 'nadogradnja u tijeku', activeJob: { id: 'j1', title: 'Nadogradnja demo' } } });
		expect(await screen.findByText('Pull imagea')).toBeInTheDocument();
		expect(screen.getByText('[>]')).toBeInTheDocument();
		expect(screen.getByText(t('nadogradnja.izvodiSe', { node: 'n1' }))).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('nadogradnja.pokreni') })).toBeNull();
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/jobs/j1').length).toBeGreaterThan(1));
	});

	it('startsWithExpectedHeadAfterConfirm', async () => {
		let polls = 0;
		const calls = stub((method, url) => {
			if (url === '/api/services/demo/upgrade' && method === 'POST') return json({ jobId: 'j2' });
			if (url === '/api/jobs/j2') {
				polls++;
				return json({
					id: 'j2',
					title: 'Nadogradnja demo (db: 16-alpine na 17-alpine)',
					status: polls > 1 ? 'ok' : 'running',
					steps: [{ name: 'Commit', status: polls > 1 ? 'ok' : 'running', detail: null }],
					log: '',
					startedAt: '2026-11-10T10:00:00Z',
					finishedAt: null
				});
			}
			return undefined;
		});
		const onchanged = renderTab();
		const go = await screen.findByRole('button', { name: t('nadogradnja.pokreni') });
		await waitFor(() => expect(go).not.toBeDisabled());
		await fireEvent.click(go);
		await fireEvent.click(screen.getByRole('button', { name: t('nadogradnja.potvrdaDa') }));
		const post = calls.find((c) => c.url === '/api/services/demo/upgrade' && c.method === 'POST');
		expect(post?.body).toEqual({ container: 'db', tag: '17-alpine', backupBefore: true, expectedHead: 'h1' });
		await screen.findByText(/Nadogradnja gotova/);
		expect(onchanged).toHaveBeenCalled();
	});

	it('rolledBackShowsMessage', async () => {
		stub((method, url) => {
			if (url === '/api/jobs/j3')
				return json({
					id: 'j3',
					title: 'Nadogradnja demo (db: 16-alpine na 17-alpine)',
					status: 'rolled-back',
					steps: [{ name: 'Health check', status: 'failed', detail: 'db ne radi' }],
					log: '→ Health check\nLOG-POSLA db exited 1\n',
					startedAt: '2026-11-10T10:00:00Z',
					finishedAt: '2026-11-10T10:05:00Z'
				});
			return undefined;
		});
		const onchanged = renderTab({ detail: { ...DETAIL, activeJob: { id: 'j3', title: 'Nadogradnja demo' } } });
		expect(await screen.findByText(t('nadogradnja.vracenoNa', { tag: '16-alpine' }))).toBeInTheDocument();
		expect(screen.getByText(/LOG-POSLA db exited 1/)).toBeInTheDocument();
		expect(screen.getByText('db ne radi')).toBeInTheDocument();
		expect(onchanged).toHaveBeenCalled();
		// obrazac se vraća za novi pokušaj
		expect(await screen.findByRole('button', { name: t('nadogradnja.pokreni') })).toBeInTheDocument();
	});

	it('abortedJobIsNeutralFailedRollbackIsAlarm', async () => {
		const failedJob = (id: string) =>
			json({
				id,
				title: 'Nadogradnja demo (db: 16-alpine na 17-alpine)',
				status: 'failed',
				steps: [{ name: 'Skripta backupa', status: 'failed', detail: 'disk pun' }],
				log: 'LOG-POSLA',
				startedAt: '2026-11-10T10:00:00Z',
				finishedAt: '2026-11-10T10:01:00Z'
			});
		stub((method, url) => (url.startsWith('/api/jobs/') ? failedJob(url.slice('/api/jobs/'.length)) : undefined));
		renderTab({
			detail: { ...DETAIL, activeJob: { id: 'j5', title: 'x' }, lastUpgrade: { job: 'j5', state: 'aborted' } }
		});
		expect(await screen.findByText(t('nadogradnja.nijePokrenuto'))).toBeInTheDocument();
		expect(screen.queryByText(t('nadogradnja.neuspjelo'))).toBeNull();
		expect(screen.getByText('disk pun')).toBeInTheDocument();
		cleanup();

		renderTab({
			detail: { ...DETAIL, activeJob: { id: 'j6', title: 'x' }, lastUpgrade: { job: 'j6', state: 'failed' } }
		});
		expect(await screen.findByText(t('nadogradnja.neuspjelo'))).toBeInTheDocument();
		cleanup();

		// detalj još ne zna za ovaj posao: bez tvrdnje da servis možda ne radi
		renderTab({
			detail: { ...DETAIL, activeJob: { id: 'j7', title: 'x' }, lastUpgrade: { job: 'j1', state: 'failed' } }
		});
		expect(await screen.findByText(t('nadogradnja.neuspjeloNepoznato'))).toBeInTheDocument();
	});

	it('jobGoneStopsFollowing', async () => {
		const calls = stub((method, url) =>
			url === '/api/jobs/j8' ? new Response(JSON.stringify({ error: 'nema' }), { status: 404 }) : undefined
		);
		const onchanged = renderTab({ detail: { ...DETAIL, activeJob: { id: 'j8', title: 'Nadogradnja demo' } } });
		expect(await screen.findByText(t('nadogradnja.posaoNedostupan'))).toBeInTheDocument();
		await waitFor(() => expect(onchanged).toHaveBeenCalled());
		const polls = calls.filter((c) => c.url === '/api/jobs/j8').length;
		await new Promise((r) => setTimeout(r, 40));
		expect(calls.filter((c) => c.url === '/api/jobs/j8').length).toBe(polls);
		// obrazac je opet dostupan
		expect(await screen.findByRole('button', { name: t('nadogradnja.pokreni') })).toBeInTheDocument();
	});

	it('jobFollowGivesUpAfterRepeatedErrors', async () => {
		const calls = stub((method, url) => (url === '/api/jobs/j9' ? new Response('x', { status: 502 }) : undefined));
		renderTab({ detail: { ...DETAIL, activeJob: { id: 'j9', title: 'Nadogradnja demo' } } });
		expect(await screen.findByText(t('nadogradnja.posaoNedostupan'))).toBeInTheDocument();
		expect(calls.filter((c) => c.url === '/api/jobs/j9').length).toBe(10);
	});

	it('startConfirmNamesPgDowntimeAndMissingBackup', async () => {
		stub();
		renderTab();
		const go = await screen.findByRole('button', { name: t('nadogradnja.pokreni') });
		await waitFor(() => expect(go).not.toBeDisabled());
		await fireEvent.click(go);
		const dialog = screen.getByRole('alertdialog');
		expect(dialog).toHaveTextContent(
			t('nadogradnja.potvrdaPg', { od: '16', do: '17', zastoj: t('nadogradnja.potvrdaPgZastoj', { n: 6 }) })
		);
		await fireEvent.click(screen.getByRole('button', { name: t('potvrda.odustani') }));

		// manja verzija bez backupa: potvrda to kaže
		await fireEvent.change(screen.getByLabelText(t('nadogradnja.novaVerzija')), { target: { value: '16.4-alpine' } });
		const box = screen.getByRole('checkbox', { name: t('nadogradnja.backupKvacica') });
		await waitFor(() => expect(box).not.toBeDisabled());
		await fireEvent.click(box);
		await screen.findByText('KORAK-SA-SERVERA 16.4-alpine');
		await waitFor(() => expect(go).not.toBeDisabled());
		await fireEvent.click(go);
		const second = screen.getByRole('alertdialog');
		expect(second).toHaveTextContent(t('nadogradnja.potvrdaBezBackupa'));
		expect(second).not.toHaveTextContent(/nova glavna verzija/);
	});

	it('pgReleaseHiddenWhileJobRuns', async () => {
		stub((method, url) =>
			url === '/api/jobs/j1'
				? json({ id: 'j1', title: 'Nadogradnja demo', status: 'running', steps: [], log: '', startedAt: '', finishedAt: null })
				: undefined
		);
		renderTab({
			detail: { ...DETAIL, busy: 'nadogradnja u tijeku', activeJob: { id: 'j1', title: 'Nadogradnja demo' } },
			attention: [{ kind: 'pg-major-unresolved', severity: 'error', message: 'stari podaci u y' }]
		});
		expect(await screen.findByText('stari podaci u y')).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('nadogradnja.pgPusti') })).toBeNull();
	});

	it('blockingWarningDisablesStart', async () => {
		stub((method, url, body) => {
			if (url === '/api/services/demo/upgrade/plan') {
				const p = plan(body as never);
				return json({
					...p,
					warnings: [{ code: 'SERVICE_NOT_IN_SYNC', container: null, message: 'servis ima drift' }]
				});
			}
			return undefined;
		});
		renderTab();
		expect(await screen.findByText('servis ima drift')).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('nadogradnja.pokreni') })).toBeDisabled();
	});

	it('dismissAttentionCallsDelete', async () => {
		const calls = stub();
		const onchanged = renderTab({
			attention: [
				{ kind: 'backup-late', severity: 'warn', message: 'Backup kasni' },
				{
					kind: 'upgrade-interrupted',
					severity: 'warn',
					message: 'Nadogradnja prekinuta usred posla; provjeri drift i stanje kontejnera (db: a na b)'
				}
			]
		});
		expect(await screen.findByText(/Nadogradnja prekinuta usred posla/)).toBeInTheDocument();
		expect(screen.queryByText('Backup kasni')).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: t('nadogradnja.pregledano') }));
		await waitFor(() =>
			expect(calls.some((c) => c.method === 'DELETE' && c.url === '/api/services/demo/upgrade/attention')).toBe(true)
		);
		await waitFor(() => expect(onchanged).toHaveBeenCalled());
	});

	it('busyServiceShownInList', async () => {
		const { default: ServicesTable } = await import('../ServicesTable.svelte');
		render(ServicesTable, {
			services: [
				{
					name: 'demo',
					node: 'n1',
					domain: null,
					state: 'ok',
					containers: [],
					upgrade: { container: 'db', tag: '17-alpine', kind: 'MAJOR' },
					busy: 'nadogradnja u tijeku'
				}
			]
		});
		expect(screen.getByText('nadogradnja u tijeku')).toBeInTheDocument();
		expect(screen.queryByText('17-alpine dostupan')).toBeNull();
	});

	it('helpers', () => {
		expect(fromTagOfJob('Nadogradnja demo (db: 16-alpine na 17-alpine)')).toBe('16-alpine');
		expect(fromTagOfJob('Nešto drugo')).toBeNull();
		// vrsta odlučuje, ne početak teksta
		const all = [
			{ kind: 'kept-dir', severity: 'warn', message: 'Nadogradnja: stari direktorij x' },
			{ kind: 'upgrade-failed', severity: 'error', message: 'povratak nije uspio' },
			{ kind: 'pg-major-unresolved', severity: 'error', message: 'stari podaci u y' },
			{ kind: 'move-failed', severity: 'error', message: 'Nadogradnja? ne, premještanje' }
		];
		expect(upgradeAttention(all)).toEqual(['povratak nije uspio']);
		expect(pgMajorAttention(all)).toEqual(['stari podaci u y']);
		expect(attentionTab('move-failed')).toBe('postavke');
		expect(attentionTab('move-commit-unknown')).toBe('postavke');
		expect(attentionTab('pg-major-unresolved')).toBe('nadogradnja');
		expect(attentionTab('verify-failed')).toBe('backup');
		expect(attentionTab('kept-dir')).toBe('nadogradnja');
	});

	it('keptDirAttentionClearedAfterNodeCheck', async () => {
		let present = ['/services/demo/_old/pg.15-20261101-000000'];
		const calls = stub((method, url) =>
			method === 'DELETE' && url === '/api/services/demo/upgrade/kept-dirs'
				? json({ removed: present.length ? 0 : 1, present })
				: undefined
		);
		const msg = 'Stari direktorij /services/demo/_old/pg.15-20261101-000000 na nodeu edge ostaje';
		const onchanged = renderTab({ attention: [{ kind: 'kept-dir', severity: 'warn', message: msg }] });
		expect(await screen.findByText(msg)).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('nadogradnja.staroProvjeri') }));
		expect(
			await screen.findByText(t('nadogradnja.staroJosPostoji', { putanje: present.join(', ') }))
		).toBeInTheDocument();
		present = [];
		await fireEvent.click(screen.getByRole('button', { name: t('nadogradnja.staroProvjeri') }));
		expect(await screen.findByText(t('nadogradnja.staroUklonjeno', { n: 1 }))).toBeInTheDocument();
		expect(calls.filter((c) => c.method === 'DELETE')).toHaveLength(2);
		expect(onchanged).toHaveBeenCalled();
	});

	it('pgMajorReleaseNeedsSeparateConfirm', async () => {
		const calls = stub();
		const pg =
			'Nova glavna verzija Postgresa ili povratak nije dovršen (posao radi ili je prekinut): stari podaci u' +
			' /services/demo/_data/pg ili /services/demo/_old/pg.15-20261110-093000.';
		const onchanged = renderTab({ attention: [{ kind: 'pg-major-unresolved', severity: 'error', message: pg }] });
		expect(await screen.findByText(pg)).toBeInTheDocument();
		// „Pregledano“ ga ne nudi; potrebna je zasebna potvrda
		expect(screen.queryByRole('button', { name: t('nadogradnja.pregledano') })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: t('nadogradnja.pgPusti') }));
		const dialog = await screen.findByRole('alertdialog');
		expect(dialog.textContent).toContain('/services/demo/_old/pg.15-20261110-093000');
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		// ime servisa upisuje korisnik; dotad potvrda nije moguća
		const yes = screen.getByRole('button', { name: t('nadogradnja.pgPustiDa') });
		expect(yes).toBeDisabled();
		const field = within(dialog).getByLabelText(t('potvrda.upisi', { ime: 'demo' }));
		await fireEvent.input(field, { target: { value: 'dem' } });
		expect(yes).toBeDisabled();
		await fireEvent.input(field, { target: { value: 'demo' } });
		expect(yes).not.toBeDisabled();
		await fireEvent.click(yes);
		await waitFor(() =>
			expect(
				calls.some(
					(c) => c.method === 'DELETE' && c.url === '/api/services/demo/upgrade/pg-major?confirm=demo'
				)
			).toBe(true)
		);
		await waitFor(() => expect(onchanged).toHaveBeenCalled());
	});
});
