import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { SelfUpgradeMarker, SelfUpgradeOverview, SelfUpgradePlan } from '#lib/api.ts';
import SpaasUpgrade from './SpaasUpgrade.svelte';
import { failedMarker, planReady, waitForUpgrade } from './spaasUpgrade.ts';

type Call = { method: string; url: string; body: unknown };
let calls: Call[] = [];
let overview: SelfUpgradeOverview;
let plan: SelfUpgradePlan;
/** odgovori GET /api/system/upgrade nakon pokretanja, redom (zadnji se ponavlja); null = kontroler ne odgovara */
let afterStart: (SelfUpgradeOverview | null)[] = [];
let started = false;

const CLEAN_PLAN: SelfUpgradePlan = {
	from: '0.9.0',
	to: '0.9.1',
	fromImage: 'ghcr.io/slavus/spaas-controller:0.9.0',
	toImage: 'ghcr.io/slavus/spaas-controller:0.9.1',
	head: 'abc1234',
	steps: ['docker pull', 'backup'],
	blockers: []
};

function base(marker: SelfUpgradeMarker | null = null): SelfUpgradeOverview {
	return {
		current: '0.9.0',
		options: {
			current: '0.9.0',
			image: 'ghcr.io/slavus/spaas-controller:0.9.0',
			tags: ['0.9.1', '0.10.0'],
			checkedAt: '2026-11-13T10:00:00Z',
			error: null,
			refreshing: false
		},
		marker,
		head: 'abc1234'
	};
}

function json(v: unknown) {
	return new Response(JSON.stringify(v));
}

beforeEach(() => {
	calls = [];
	started = false;
	overview = base({ id: '20261101-100000-aaaaaa', from: '0.8.0', to: '0.9.0', status: 'done' });
	plan = CLEAN_PLAN;
	afterStart = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			calls.push({ method, url, body: init.body ? JSON.parse(String(init.body)) : null });
			if (url === '/api/system/upgrade' && method === 'GET') {
				if (!started) return json(overview);
				const next = afterStart.length > 1 ? afterStart.shift()! : afterStart[0];
				if (next === null) throw new TypeError('Failed to fetch');
				return json(next);
			}
			if (url === '/api/public') return json({ setupRequired: false, defaultLanguage: 'hr' });
			if (url.startsWith('/api/system/upgrade/plan')) return json(plan);
			if (url === '/api/system/upgrade' && method === 'POST') {
				started = true;
				return json({ jobId: 'job-1' });
			}
			if (url === '/api/jobs/job-1')
				return json({
					id: 'job-1',
					title: 'Nadogradnja spaasa na 0.9.1',
					status: 'ok',
					steps: [{ name: 'Kontroler se ponovno pokreće', status: 'ok', detail: '' }],
					log: '',
					startedAt: '2026-11-13T10:15:00Z',
					finishedAt: '2026-11-13T10:15:30Z'
				});
			return json({});
		})
	);
});

afterEach(() => vi.unstubAllGlobals());

const fast = { sleep: () => Promise.resolve() };

async function openDialog(tag = '0.9.1') {
	render(SpaasUpgrade, { props: { waitDeps: fast } });
	const btn = await screen.findByRole('button', { name: t('klaster.verzijaNadogradi', { verzija: tag }) });
	await fireEvent.click(btn);
	await screen.findByTestId('upgrade-plan');
}

function confirmButton() {
	return screen.getByRole('button', { name: t('klaster.verzijaPotvrdi') });
}

describe('SpaasUpgrade', () => {
	it('refreshTimerClearedOnDestroy: odgođeno ponovno učitavanje ne stiže nakon zatvaranja', async () => {
		const { unmount } = render(SpaasUpgrade, { props: { waitDeps: fast } });
		const btn = await screen.findByRole('button', { name: t('klaster.verzijaOsvjezi') });
		vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
		try {
			await fireEvent.click(btn);
			await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
			unmount();
			const before = calls.length;
			await vi.advanceTimersByTimeAsync(5000);
			expect(calls.length).toBe(before);
		} finally {
			vi.useRealTimers();
		}
	});

	it('planBlockersShown: blokade crveno, potvrda onemogućena, ništa se ne pokreće', async () => {
		plan = {
			...CLEAN_PLAN,
			blockers: [{ code: 'JOBS_RUNNING', message: 'U tijeku je posao „Backup“' }]
		};
		await openDialog();
		expect(screen.getByTestId('spaas-version')).toHaveTextContent('0.9.0');
		expect(screen.getByTestId('upgrade-blockers')).toHaveTextContent('U tijeku je posao „Backup“');
		// na drugom jeziku: prijevod koda i poruka poslužitelja kao detalj
		const { blockerDetail } = await import('./spaasUpgrade.ts');
		expect(blockerDetail('Prijevod', 'U tijeku je posao „Backup“')).toBe('Prijevod (U tijeku je posao „Backup“)');
		expect(blockerDetail(null, 'poruka')).toBe('poruka');
		expect(confirmButton()).toBeDisabled();
		await fireEvent.click(confirmButton());
		expect(calls.some((c) => c.method === 'POST' && c.url === '/api/system/upgrade')).toBe(false);
		expect(planReady(plan)).toBe(false);
		expect(planReady(CLEAN_PLAN)).toBe(true);
		// upozorenje o nedostupnosti GUI-ja
		expect(screen.getByText(t('klaster.verzijaUpozorenje'))).toBeInTheDocument();
	});

	it('waitsAndShowsResult: posao, čekanje dok kontroler ne odgovori, pa uspjeh', async () => {
		afterStart = [
			null,
			null,
			// stari zapis još vidljiv, pa novi u tijeku, pa gotov
			overview,
			{ ...base({ id: '20261113-101500-bbbbbb', from: '0.9.0', to: '0.9.1', status: 'pending' }) },
			{
				...base({ id: '20261113-101500-bbbbbb', from: '0.9.0', to: '0.9.1', status: 'done' }),
				current: '0.9.1'
			}
		];
		await openDialog();
		await waitFor(() => expect(confirmButton()).not.toBeDisabled());
		await fireEvent.click(confirmButton());
		const res = await screen.findByTestId('upgrade-result');
		expect(res).toHaveTextContent(t('klaster.verzijaGotovo', { verzija: '0.9.1' }));
		const post = calls.find((c) => c.method === 'POST' && c.url === '/api/system/upgrade');
		expect(post?.body).toEqual({ tag: '0.9.1', expectedHead: 'abc1234' });
		expect(calls.some((c) => c.url === '/api/public')).toBe(true);
		await waitFor(() => expect(screen.getByTestId('spaas-version')).toHaveTextContent('0.9.1'));
		expect(screen.queryByTestId('upgrade-rolled-back')).toBeNull();
	});

	it('rolledBackBanner: povratak s razlogom, i kad format repoa nije vraćen', async () => {
		overview = base({
			id: '20261113-101500-bbbbbb',
			from: '0.9.0',
			to: '0.9.1',
			status: 'rolled-back',
			reason: 'novi kontroler nije spreman u 300 s',
			formatReverted: false
		});
		render(SpaasUpgrade, { props: { waitDeps: fast } });
		const banner = await screen.findByTestId('upgrade-rolled-back');
		expect(banner).toHaveTextContent(
			t('klaster.verzijaVracena', { verzija: '0.9.1', od: '0.9.0', razlog: 'novi kontroler nije spreman u 300 s' })
		);
		expect(banner).toHaveTextContent(t('klaster.verzijaFormatNijeVracen'));
		expect(failedMarker({ id: 'x', from: 'a', to: 'b', status: 'done' })).toBeNull();
	});

	it('waitForUpgrade: zapis drugog id-a i ne pending; istek vremena', async () => {
		let now = 0;
		const deps = {
			publicInfo: () => Promise.resolve({}),
			overview: () => Promise.resolve(base({ id: 'old', from: 'a', to: 'b', status: 'done' })),
			sleep: () => {
				now += 3000;
				return Promise.resolve();
			},
			now: () => now
		};
		expect(await waitForUpgrade('old', deps, 3000, 10_000)).toEqual({ status: 'timeout' });
		const rolled = { id: 'new', from: 'a', to: 'b', status: 'rolled-back' as const, reason: 'x' };
		const out = await waitForUpgrade('old', { ...deps, overview: () => Promise.resolve(base(rolled)) });
		expect(out).toEqual({ status: 'rolled-back', marker: rolled });
	});
});
