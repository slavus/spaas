import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { ControllerBackupStatus } from '#lib/api.ts';
import ControllerBackup from './ControllerBackup.svelte';

type Call = { method: string; url: string };
let calls: Call[] = [];
let status: ControllerBackupStatus;

function base(over: Partial<ControllerBackupStatus> = {}): ControllerBackupStatus {
	return {
		available: true,
		unavailableCode: null,
		running: false,
		lastAttempt: '2026-11-16T03:31:00Z',
		lastSuccess: '2026-11-16T03:31:00Z',
		snapshotId: 'abc123def4567890',
		errorCode: null,
		errorDetail: null,
		trigger: 'schedule',
		recoveryKeys: 1,
		nextRun: '2026-11-17T03:31:00Z',
		...over
	};
}

beforeEach(() => {
	calls = [];
	status = base();
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			calls.push({ method, url });
			if (url === '/api/system/controller-backup' && method === 'GET') return new Response(JSON.stringify(status));
			if (url === '/api/system/controller-backup/run' && method === 'POST')
				return new Response(JSON.stringify({ jobId: 'job-1' }));
			return new Response('{}', { status: 404 });
		})
	);
});

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('backup kontrolera', () => {
	it('prikazuje zadnju snimku i pokreće backup odmah', async () => {
		render(ControllerBackup);
		expect(await screen.findByText('abc123de')).toBeInTheDocument();
		expect(screen.queryByTestId('kb-greska')).toBeNull();
		expect(screen.queryByTestId('kb-bez-recovery')).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: t('kontrolerBackup.pokreni') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
		const link = await screen.findByRole('link', { name: t('posao.otvori') });
		expect(link.getAttribute('href')).toBe('/jobs/job-1');
	});

	it('greška zadnjeg pokušaja i upozorenje bez recovery ključa', async () => {
		status = base({
			errorCode: 'CONTROLLER_BACKUP_FAILED',
			errorDetail: 'Fatal: unable to open repository',
			recoveryKeys: 0
		});
		render(ControllerBackup);
		const err = await screen.findByTestId('kb-greska');
		expect(err.textContent).toContain('Fatal: unable to open repository');
		expect(err.textContent).toContain(t('greska.kod.CONTROLLER_BACKUP_FAILED'));
		const warn = screen.getByTestId('kb-bez-recovery');
		expect(warn.querySelector('a')?.getAttribute('href')).toBe('/settings/secrets');
	});

	it('JVM image bez restica: kaže zašto i ne nudi pokretanje', async () => {
		status = base({ available: false, unavailableCode: 'CONTROLLER_BACKUP_UNAVAILABLE', lastSuccess: null });
		render(ControllerBackup);
		const off = await screen.findByTestId('kb-iskljucen');
		expect(off.textContent).toContain(t('greska.kod.CONTROLLER_BACKUP_UNAVAILABLE'));
		expect(screen.getByRole('button', { name: t('kontrolerBackup.pokreni') })).toBeDisabled();
	});
});
