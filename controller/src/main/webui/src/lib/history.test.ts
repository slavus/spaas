import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import {
	acceptedInfo,
	backupLabel,
	canRollback,
	driftActionsBlocked,
	driftKey,
	driftTitle,
	envMissingOnNode,
	nodeOverwriteInfo,
	overwriteQuestion,
	parseDriftKey,
	secretKeys,
	sourceLabel
} from '#lib/history.ts';
import { when } from '#lib/format.ts';
import HistoryCompact from '#lib/HistoryCompact.svelte';

const { goto } = vi.hoisted(() => ({ goto: vi.fn() }));
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/history') } }));

const { default: HistoryPage } = await import('../routes/history/+page.svelte');

type Call = { method: string; url: string };

const drift = {
	kind: 'service' as const,
	subject: 'demo',
	node: 'edge',
	detectedAt: '2026-11-08T10:00:00Z',
	diff: '-a\n+b\n',
	files: ['compose.yml'],
	acceptBlocked: null
};

function stub(calls: Call[]) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			calls.push({ method: init?.method ?? 'GET', url });
			const body = url.endsWith('/accept') ? { commit: 'abcdef1234' } : null;
			return new Response(body === null ? null : JSON.stringify(body), { status: body === null ? 204 : 200 });
		})
	);
}

const commit = (source: string, service: string | null) => ({
	id: 'a'.repeat(40),
	shortId: 'aaaaaaa',
	message: 'poruka',
	author: 'admin',
	time: '2026-11-08T10:00:00Z',
	paths: [],
	source,
	service
});

afterEach(() => vi.unstubAllGlobals());

describe('povijest', () => {
	it('oznaka izvora', () => {
		expect(sourceLabel('gui')).toBe(t('povijest.izvorGui'));
		expect(sourceLabel('push')).toBe(t('povijest.izvorPush'));
		expect(sourceLabel('nešto')).toBe(t('povijest.izvorPush'));
	});

	it('compactHistoryDriftActions: prihvati zove accept, pregazi traži potvrdu', async () => {
		const calls: Call[] = [];
		stub(calls);
		const onchanged = vi.fn();
		render(HistoryCompact, { commits: [commit('gui', 'demo')], drifts: [drift], running: [], onchanged });

		await fireEvent.click(screen.getByRole('button', { name: t('povijest.prihvati') }));
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/drift/service/demo/accept')).toHaveLength(1));
		expect(onchanged).toHaveBeenCalled();

		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregazi') }));
		expect(screen.getByRole('alertdialog')).toBeTruthy();
		expect(calls.filter((c) => c.url.endsWith('/overwrite'))).toHaveLength(0);
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregaziDa') }));
		await waitFor(() =>
			expect(calls.filter((c) => c.url === '/api/drift/service/demo/overwrite')).toHaveLength(1)
		);
	});

	it('driftAllKindsTitled: naslov po vrsti, drift koji se ne može prihvatiti nema aktivno prihvaćanje', async () => {
		const caddy = {
			...drift,
			kind: 'caddy' as const,
			subject: 'edge',
			files: ['Caddyfile'],
			acceptBlocked: 'generirani dio se iscrtava iz app.yml i ruta'
		};
		const nodeDrift = { ...drift, kind: 'node' as const, subject: 'hel10', node: 'hel10', files: ['sysctl/x'] };
		expect(driftTitle(caddy)).toBe('Caddyfile na edge promijenjen ručno');
		expect(driftTitle(nodeDrift)).toBe('node hel10 odstupa od profila');
		expect(driftTitle(drift)).toBe(t('povijest.drift', { servis: 'demo', node: 'edge' }));
		expect(driftKey(caddy)).toBe('caddy/edge');
		expect(parseDriftKey('demo')).toBe('service/demo');
		expect(parseDriftKey('node/hel10')).toBe('node/hel10');
		expect(secretKeys('=== compose.yml ===\n+ A (tajna)\n=== .env ===\n~ DB_PASSWORD (tajna)\n+ B\n')).toEqual([
			'DB_PASSWORD'
		]);

		const calls: Call[] = [];
		stub(calls);
		render(HistoryCompact, { commits: [], drifts: [drift, caddy, nodeDrift], running: [], onchanged: () => {} });
		expect(screen.getByText('Caddyfile na edge promijenjen ručno')).toBeTruthy();
		expect(screen.getByText('node hel10 odstupa od profila')).toBeTruthy();
		expect(screen.getByText(t('povijest.nijeMoguce', { razlog: caddy.acceptBlocked }))).toBeTruthy();
		// sve vrste imaju akcije (node od Taska 12); Caddy u generiranom dijelu se samo pregazuje
		expect(screen.queryAllByText(t('povijest.vrstaBezAkcija'))).toHaveLength(0);
		const accepts = screen.getAllByRole('button', { name: t('povijest.prihvati') });
		expect(accepts.map((b) => (b as HTMLButtonElement).disabled)).toEqual([false, true, false]);
		const overwrites = screen.getAllByRole('button', { name: t('povijest.pregazi') });
		expect(overwrites.map((b) => (b as HTMLButtonElement).disabled)).toEqual([false, false, false]);
		expect(driftActionsBlocked(caddy)).toBeNull();
		expect(driftActionsBlocked(nodeDrift)).toBeNull();

		await fireEvent.click(accepts[0]);
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/drift/service/demo/accept')).toHaveLength(1));
		await fireEvent.click(accepts[2]);
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/drift/node/hel10/accept')).toHaveLength(1));
		expect(envMissingOnNode('=== .env ===\ndatoteka nedostaje na nodeu\n')).toBe(true);
		expect(envMissingOnNode('=== compose.yml ===\ndatoteka nedostaje na nodeu\n')).toBe(false);
		expect(secretKeys('=== .env ===\n~ DB_PASSWORD (tajna) (navodnici mijenjaju tumačenje)\n')).toEqual([
			'DB_PASSWORD'
		]);
	});

	it('nodeOverwriteOpensJobOrShowsNote: pregazivanje drifta noda je posao; preuzeti server daje napomenu', async () => {
		const nodeDrift = { ...drift, kind: 'node' as const, subject: 'hel10', node: 'hel10', files: ['sysctl/x'] };
		let reply: Record<string, string> = { jobId: 'nj1' };
		const calls: Call[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				calls.push({ method: init?.method ?? 'GET', url });
				return new Response(JSON.stringify(reply), { status: 200 });
			})
		);
		goto.mockClear();
		render(HistoryCompact, { commits: [], drifts: [nodeDrift], running: [], onchanged: () => {} });
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregazi') }));
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregaziDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/nj1'));
		expect(calls.some((c) => c.method === 'POST' && c.url === '/api/drift/node/hel10/overwrite')).toBe(true);

		reply = { note: 'Preuzeti server: stavke profila kroz ojačavanje.' };
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregazi') }));
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregaziDa') }));
		expect(await screen.findByText(reply.note)).toBeTruthy();
		expect(nodeOverwriteInfo({ jobId: 'x' })).toBe(t('povijest.pregazenoNodePosao'));
		// nodeOverwriteQuestionLikeProfileCard
		expect(overwriteQuestion({ ...nodeDrift, files: ['/etc/spaas/backup/a.sh'] })).toBe(
			t('driftNoda.pregaziPotvrdaGenerirane', { node: 'hel10' })
		);
		expect(overwriteQuestion(nodeDrift)).toContain(t('driftNoda.pregaziPotvrda', { node: 'hel10' }));
		expect(nodeOverwriteInfo({ note: 'n' })).toBe('n');
	});

	it('prikazuje poslove u tijeku i oznaku izvora', () => {
		render(HistoryCompact, {
			commits: [commit('job', 'demo')],
			drifts: [],
			running: [{ jobId: 'j1', title: 'backup demo', startedAt: '2026-11-08T10:00:00Z' }],
			onchanged: () => {}
		});
		expect(screen.getByText('backup demo')).toBeTruthy();
		expect(screen.getByText(t('povijest.izvorJob'))).toBeTruthy();
		// izvor je trailer u commitu: informativan (može se krivotvoriti), nije revizijski zapis
		expect(screen.getByText(t('povijest.izvorJob')).getAttribute('title')).toBe(t('povijest.izvorNapomena'));
	});

	it('historyShowsBackupBeforeChange: redak i detalj commita navode snimku prije promjene', async () => {
		const ts = '2026-11-10T03:03:00Z';
		const withBackup = {
			...commit('job', 'demo'),
			message: 'demo: nadogradnja app 1.0 → 1.1',
			backupTs: ts,
			upgrade: { container: 'app', from: '1.0', to: '1.1', pgMajor: false }
		};
		const plain = { ...commit('gui', 'demo'), id: 'b'.repeat(40), shortId: 'bbbbbbb', backupTs: null, upgrade: null };
		expect(backupLabel(withBackup)).toBe(t('povijest.backupPrije', { kad: when(ts) }));
		expect(backupLabel(plain)).toBeNull();

		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				let body: unknown = {};
				if (url.startsWith('/api/history?')) body = { commits: [withBackup, plain], running: [] };
				else if (url === '/api/drift') body = [];
				else if (url.startsWith('/api/history/')) body = { diff: '' };
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		render(HistoryPage);
		const label = t('povijest.backupPrije', { kad: when(ts) });
		// redak na popisu i detalj (prvi commit je odabran)
		await waitFor(() => expect(screen.getAllByText(label, { exact: false })).toHaveLength(2));

		render(HistoryCompact, { commits: [withBackup, plain], drifts: [], running: [], onchanged: () => {} });
		expect(screen.getAllByText(label, { exact: false })).toHaveLength(3);
	});

	it('rollbackButtonOnlyWithBackup: gumb samo uz snimku, dijalog navodi kasnije commitove i traži ime', async () => {
		const ts = '2026-11-10T09:00:00Z';
		const withBackup = {
			...commit('gui', 'demo'),
			message: 'demo: db 15-alpine na 16-alpine',
			backupTs: ts,
			upgrade: { container: 'db', from: '15-alpine', to: '16-alpine', pgMajor: true }
		};
		const plain = { ...commit('gui', 'demo'), id: 'b'.repeat(40), shortId: 'bbbbbbb', message: 'obično', backupTs: null };
		const noService = { ...commit('gui', null), id: 'c'.repeat(40), shortId: 'ccccccc', message: 'klaster', backupTs: ts };
		expect(canRollback(withBackup)).toBe(true);
		expect(canRollback(plain)).toBe(false);
		expect(canRollback(noService)).toBe(false);

		const calls: { method: string; url: string; body: unknown }[] = [];
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init: RequestInit) => {
				const method = init?.method ?? 'GET';
				calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : null });
				let body: unknown = {};
				if (url.startsWith('/api/history?')) body = { commits: [withBackup, plain], running: [] };
				else if (url === '/api/drift') body = [];
				else if (url.endsWith('/rollback') && method === 'GET')
					body = {
						commit: withBackup.id,
						service: 'demo',
						snapshotTs: ts,
						method: 'kept-dir',
						laterCommits: [{ ...plain, message: 'demo: kasnija izmjena' }],
						steps: ['Sigurnosna snimka trenutnog stanja'],
						warnings: ['Promjene podataka nakon 2026-11-10T09:00:00Z se gube.']
					};
				else if (url.endsWith('/rollback')) body = { jobId: 'j9' };
				else if (url.startsWith('/api/history/')) body = { diff: '' };
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		render(HistoryPage);
		const button = await screen.findByRole('button', { name: t('povijest.vratiPrije') });
		await fireEvent.click(button);

		const dialog = await screen.findByRole('dialog');
		expect(dialog.textContent).toContain(t('vracanje.povratak.naslov', { ime: 'demo', commit: 'aaaaaaa' }));
		await waitFor(() => expect(dialog.textContent).toContain('demo: kasnija izmjena'));
		expect(dialog.textContent).toContain(t('vracanje.povratak.nacini.kept-dir'));
		expect(dialog.textContent).toContain('Promjene podataka nakon 2026-11-10T09:00:00Z se gube.');
		// bez izbora opsega i cilja; bez upisanog imena nema pokretanja
		expect(screen.queryByRole('radiogroup')).toBeNull();
		const go = screen.getByRole('button', { name: t('vracanje.vrati') }) as HTMLButtonElement;
		expect(go.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText(t('vracanje.potvrdaPolje')), { target: { value: 'demo' } });
		expect(go.disabled).toBe(false);
		await fireEvent.click(go);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j9'));
		const post = calls.find((c) => c.method === 'POST');
		expect(post?.url).toBe(`/api/history/${withBackup.id}/rollback`);
		expect(post?.body).toEqual({ confirmName: 'demo' });

		// commit bez snimke nema gumba
		await fireEvent.click(screen.getAllByRole('button', { name: t('potvrda.odustani') })[0]);
		await fireEvent.click(screen.getByText('obično'));
		await waitFor(() => expect(screen.queryByRole('button', { name: t('povijest.vratiPrije') })).toBeNull());
	});

	it('rollbackRefusalShownBeforeConfirm: snimka obrisana ili servis premješten, razlog u dijalogu i bez pokretanja', async () => {
		const ts = '2026-11-10T09:00:00Z';
		const withBackup = { ...commit('gui', 'demo'), message: 'demo: nadogradnja', backupTs: ts, upgrade: null };
		const reason = 'Servis demo je od snimke premješten (bio je na nodeu edge, sada je na n2)';
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				if (url.startsWith('/api/history?')) return new Response(JSON.stringify({ commits: [withBackup], running: [] }));
				if (url === '/api/drift') return new Response('[]');
				if (url.endsWith('/rollback'))
					return new Response(
						JSON.stringify({ violations: [{ code: 'ROLLBACK_NODE_CHANGED', container: null, message: reason }] }),
						{ status: 422 }
					);
				return new Response(JSON.stringify({ diff: '' }));
			})
		);
		render(HistoryPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('povijest.vratiPrije') }));
		const dialog = await screen.findByRole('dialog');
		await waitFor(() => expect(dialog.textContent).toContain(reason));
		await fireEvent.input(screen.getByLabelText(t('vracanje.potvrdaPolje')), { target: { value: 'demo' } });
		expect((screen.getByRole('button', { name: t('vracanje.vrati') }) as HTMLButtonElement).disabled).toBe(true);
	});
	it('caddyDriftActionsReportOutcome: bez commita, greška primjene, pitanje po edgeu', async () => {
		expect(acceptedInfo({ commit: null, warnings: ['Bez promjene: ništa nije commitano'] })).toBe(
			`${t('povijest.bezCommita')} Bez promjene: ništa nije commitano`
		);
		expect(acceptedInfo({ commit: 'abcdef1234', applyError: 'reload' })).toBe(
			`${t('povijest.prihvaceno', { commit: 'abcdef1' })} ${t('povijest.nijePrimijenjeno', { greska: 'reload' })}`
		);
		const caddy = { ...drift, kind: 'caddy' as const, subject: 'edge', files: ['Caddyfile'] };
		expect(overwriteQuestion(caddy)).toBe(t('povijest.pregaziPotvrdaCaddy', { node: 'edge' }));

		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string) => {
				const body = url.endsWith('/overwrite') ? { applyError: 'vatrozid edgea čeka' } : { commit: null };
				return new Response(JSON.stringify(body), { status: 200 });
			})
		);
		render(HistoryCompact, { commits: [], drifts: [caddy], running: [], onchanged: () => {} });
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.prihvati') }));
		expect((await screen.findByRole('status')).textContent).toBe(t('povijest.bezCommita'));
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregazi') }));
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregaziDa') }));
		await waitFor(() =>
			expect(screen.getByRole('status').textContent).toBe(
				`${t('povijest.pregazenoCaddy', { node: 'edge' })} vatrozid edgea čeka`
			)
		);
	});
});
