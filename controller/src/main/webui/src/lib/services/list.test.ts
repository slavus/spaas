import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, fireEvent, within } from '@testing-library/svelte';
import type { ServiceSummary } from '#lib/api.ts';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { emptyFilter, filterServices, matchesQuery, teamsOf } = await import('./list');
const { default: Page } = await import('../../routes/services/+page.svelte');

function svc(name: string, over: Partial<ServiceSummary> = {}): ServiceSummary {
	return {
		name,
		node: 'n1',
		domain: `${name}.test.local`,
		state: 'ok',
		containers: [{ name: 'web', image: `ghcr.io/x/${name}:1`, backup: 'files' }],
		backupState: 'ok',
		running: { up: 1, total: 1 },
		...over
	};
}

const SERVICES: ServiceSummary[] = [
	svc('n8n', {
		containers: [
			{ name: 'n8n', image: 'n8nio/n8n:1.60', backup: 'files' },
			{ name: 'db', image: 'postgres:16', backup: 'postgres' }
		],
		exposed: 'n8n'
	}),
	svc('wiki', { node: 'n2', backupState: 'failed', attention: [{ kind: 'backup-failed', severity: 'error', message: 'backup nije uspio' }] }),
	svc('interni', { domain: null, running: { up: 0, total: 2 } }),
	svc('ghost', { node: 'n2', domain: 'ghost.example.org', state: 'drift' })
];

const names = (l: ServiceSummary[]) => l.map((s) => s.name);

function stubApi(list: ServiceSummary[]): string[] {
	const urls: string[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			urls.push(url);
			return new Response(JSON.stringify(list), { status: 200 });
		})
	);
	return urls;
}

afterEach(() => vi.unstubAllGlobals());

describe('Popis servisa', () => {
	it('filtersCombine: node, stanje i pretraga vrijede istodobno', () => {
		const f = emptyFilter();
		expect(names(filterServices(SERVICES, f))).toEqual(['n8n', 'wiki', 'interni', 'ghost']);
		expect(names(filterServices(SERVICES, { ...f, node: 'n2' }))).toEqual(['wiki', 'ghost']);
		expect(names(filterServices(SERVICES, { ...f, node: 'n2', state: 'attention' }))).toEqual(['wiki', 'ghost']);
		expect(names(filterServices(SERVICES, { ...f, node: 'n2', state: 'attention', q: 'wik' }))).toEqual(['wiki']);
		expect(names(filterServices(SERVICES, { ...f, state: 'backupFailed' }))).toEqual(['wiki']);
		expect(names(filterServices(SERVICES, { ...f, state: 'internal' }))).toEqual(['interni']);
		expect(names(filterServices(SERVICES, { node: 'n1', state: 'attention', q: '', team: '' }))).toEqual([]);
	});

	it('stoppedStateShown: zaustavljen servis ima filter i oznaku, nepoznato stanje nije zaustavljeno', async () => {
		const f = { ...emptyFilter(), state: 'stopped' as const };
		expect(names(filterServices(SERVICES, f))).toEqual(['interni']);
		// bez podatka iz predmemorije servis se ne proglašava zaustavljenim
		expect(names(filterServices([svc('nepoznat', { running: null })], f))).toEqual([]);

		stubApi(SERVICES);
		render(Page);
		await screen.findByRole('link', { name: 'ghost' });
		const row = screen.getByRole('link', { name: 'interni' }).closest('tr') as HTMLElement;
		expect(within(row).getByText(t('stanje.stopped'))).toBeTruthy();
		// broj kontejnera koji rade, iz predmemorije
		expect(screen.getAllByText('0/2').length).toBe(1);
	});

	it('samo commitan servis koji nikad nije primijenjen je „nije primijenjen“, ne „zaustavljen“', async () => {
		const novi = svc('novi', { state: 'not-applied', running: { up: 0, total: 0 } });
		expect(names(filterServices([novi], { ...emptyFilter(), state: 'stopped' }))).toEqual([]);

		stubApi([novi]);
		render(Page);
		const row = (await screen.findByRole('link', { name: 'novi' })).closest('tr') as HTMLElement;
		expect(within(row).getByText(t('stanje.not-applied'))).toBeTruthy();
		expect(within(row).queryByText(t('stanje.stopped'))).toBeNull();
	});

	it('listMakesNoPerServiceRequests: jedan zahtjev za cijeli popis, bez zahtjeva po servisu', async () => {
		const urls = stubApi(SERVICES);
		render(Page);
		await screen.findByRole('link', { name: 'ghost' });
		await fireEvent.input(screen.getByPlaceholderText(t('servisi.trazi')), { target: { value: 'wiki' } });
		expect(urls).toEqual(['/api/services']);
	});

	it('listFilterByTeam: filter po timu (labels.tim), oznaka tima u retku, i dalje jedan zahtjev', async () => {
		const list = [
			svc('n8n', { labels: { tim: 'office' } }),
			svc('wiki', { labels: { tim: 'web' } }),
			svc('ghost', { labels: null })
		];
		expect(names(filterServices(list, { ...emptyFilter(), team: 'web' }))).toEqual(['wiki']);
		expect(names(filterServices(list, { ...emptyFilter(), team: '' }))).toEqual(['n8n', 'wiki', 'ghost']);
		expect(teamsOf(list)).toEqual(['office', 'web']);

		const urls = stubApi(list);
		render(Page);
		const row = (await screen.findByRole('link', { name: 'n8n' })).closest('tr') as HTMLElement;
		expect(within(row).getByText('office')).toBeTruthy();
		const select = screen.getByLabelText(t('servisi.filterTim')) as HTMLSelectElement;
		expect([...select.options].map((o) => o.value)).toEqual(['', 'office', 'web']);
		await fireEvent.change(select, { target: { value: 'office' } });
		expect(screen.queryByRole('link', { name: 'wiki' })).toBeNull();
		expect(screen.getByRole('link', { name: 'n8n' })).toBeTruthy();
		expect(urls).toEqual(['/api/services']);
	});

	it('searchMatchesImageAndDomain: pretraga ide po imenu, imageu i domeni', () => {
		const q = (s: string) => names(SERVICES.filter((x) => matchesQuery(x, s)));
		expect(q('postgres')).toEqual(['n8n']);
		expect(q('EXAMPLE.org')).toEqual(['ghost']);
		expect(q('n8nio')).toEqual(['n8n']);
		expect(q('  ')).toEqual(['n8n', 'wiki', 'interni', 'ghost']);
	});

	it('filterUpgradeOnlyWithHint: filter „ima nadogradnju“ i ?filter=upgrade, oznaka „X dostupan“', async () => {
		const hint = { container: 'n8n', tag: '1.62.0', kind: 'MINOR' as const };
		const list = [svc('n8n', { upgrade: hint }), svc('wiki', { upgrade: null }), svc('ghost')];
		expect(names(filterServices(list, { ...emptyFilter(), state: 'upgrade' }))).toEqual(['n8n']);

		window.history.replaceState({}, '', '/services?filter=upgrade');
		try {
			stubApi(list);
			render(Page);
			const row = (await screen.findByRole('link', { name: 'n8n' })).closest('tr') as HTMLElement;
			expect(within(row).getByText(t('nadogradnja.dostupan', { tag: '1.62.0' }))).toBeTruthy();
			expect(screen.queryByRole('link', { name: 'wiki' })).toBeNull();
			expect((screen.getByLabelText(t('servisi.filterStanje')) as HTMLSelectElement).value).toBe('upgrade');
		} finally {
			window.history.replaceState({}, '', '/');
		}
	});

	it('prikazuje vrstu baze u stupcu kontejnera, meta i očisti filter', async () => {
		stubApi(SERVICES);
		render(Page);
		await screen.findByRole('link', { name: 'ghost' });
		expect(screen.getByText('db (postgres)')).toBeTruthy();
		expect(screen.getByText(t('servisi.meta', { s: 4, k: 5 }))).toBeTruthy();
		expect(screen.getByRole('link', { name: t('nav.noviServis') }).getAttribute('href')).toBe('/new');

		await fireEvent.input(screen.getByPlaceholderText(t('servisi.trazi')), { target: { value: 'nema-takvog' } });
		expect(screen.getByText(t('servisi.nemaRezultata'))).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: t('servisi.ocisti') }));
		expect(screen.getByRole('link', { name: 'interni' })).toBeTruthy();
	});
});
