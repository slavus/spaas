import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { backupLabel, sourceLabel } from '#lib/history.ts';
import { when } from '#lib/format.ts';
import HistoryCompact from '#lib/HistoryCompact.svelte';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/history') } }));

const { default: HistoryPage } = await import('../routes/history/+page.svelte');

type Call = { method: string; url: string };

const drift = { service: 'demo', node: 'edge', detectedAt: '2026-11-08T10:00:00Z', diff: '-a\n+b\n' };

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
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/drift/demo/accept')).toHaveLength(1));
		expect(onchanged).toHaveBeenCalled();

		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregazi') }));
		expect(screen.getByRole('alertdialog')).toBeTruthy();
		expect(calls.filter((c) => c.url.endsWith('/overwrite'))).toHaveLength(0);
		await fireEvent.click(screen.getByRole('button', { name: t('povijest.pregaziDa') }));
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/drift/demo/overwrite')).toHaveLength(1));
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
});
