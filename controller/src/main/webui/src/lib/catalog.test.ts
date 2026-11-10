import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { CatalogEntry } from '#lib/api.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/catalog'), params: {} } }));

const { entryState, sourceProblem, vendorBlocked, waitForJob } = await import('./catalog');
const { api } = await import('./api');
const { default: Page } = await import('../routes/settings/catalog/+page.svelte');

type Call = { method: string; url: string; body: unknown };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(route: (method: string, url: string, body: unknown) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			const body = init?.body ? JSON.parse(String(init.body)) : undefined;
			calls.push({ method, url, body });
			return route(method, url, body) ?? json({});
		})
	);
	return calls;
}

afterEach(() => vi.unstubAllGlobals());

const base: CatalogEntry = {
	id: 'demo',
	version: '1.1.0',
	status: 'stable',
	name: 'Demo',
	description: 'Demo servis',
	builtin: false,
	installedVersion: null,
	installedFrom: null,
	updateAvailable: false,
	modified: false,
	commitMismatch: false,
	localTemplate: false,
	error: null
};

describe('pravila kataloga', () => {
	it('izvor: samo https bez vjerodajnica, ref je tag ili puni commit', () => {
		for (const url of [
			'http://example.com/k.git',
			'ssh://git@example.com/k.git',
			'git@example.com:org/k.git',
			'file:///srv/k',
			'https://user:pw@example.com/k.git',
			'https://token@example.com/k.git',
			'https://example.com/k.git?x=1',
			''
		]) {
			expect(sourceProblem('glavni', url, 'v1'), url).toBe('katalog.greskaUrl');
		}
		for (const ref of ['main~1', 'refs/heads/main', 'HEAD', 'abc123', 'a/b', '']) {
			expect(sourceProblem('glavni', 'https://example.com/k.git', ref), ref).toBe('katalog.greskaRef');
		}
		expect(sourceProblem('Ne valja', 'https://example.com/k.git', 'v1')).toBe('katalog.greskaIme');
		expect(sourceProblem('glavni', 'https://github.com/slavus/spaas-catalog.git', 'v1.0.0')).toBeNull();
		expect(sourceProblem('glavni', 'https://example.com/k.git', '0123456789abcdef0123456789abcdef01234567')).toBeNull();
	});

	it('stanje unosa', () => {
		expect(entryState(base, 'glavni')).toBe('available');
		expect(entryState({ ...base, error: 'sha256 se ne podudara' }, 'glavni')).toBe('invalid');
		expect(entryState({ ...base, localTemplate: true }, 'glavni')).toBe('local');
		expect(entryState({ ...base, installedVersion: '1.0.0', installedFrom: 'glavni', updateAvailable: true }, 'glavni')).toBe(
			'update'
		);
		expect(entryState({ ...base, installedVersion: '1.1.0', installedFrom: 'glavni' }, 'glavni')).toBe('installed');
		expect(entryState({ ...base, installedVersion: '1.0.0', installedFrom: 'drugi' }, 'glavni')).toBe('otherCatalog');
		// lokalna izmjena iste verzije nije nova verzija, nego zasebno stanje
		expect(
			entryState({ ...base, installedVersion: '1.1.0', installedFrom: 'glavni', modified: true }, 'glavni')
		).toBe('modified');
	});

	it('nacrt se ne vendora bez izričitog „koristi nacrt“', () => {
		const draft = { ...base, status: 'draft' };
		expect(vendorBlocked(draft, false)).toBe('katalog.trebaNacrt');
		expect(vendorBlocked(draft, true)).toBeNull();
		expect(vendorBlocked({ ...base, error: 'x' }, true)).toBe('katalog.neispravan');
		expect(vendorBlocked({ ...base, localTemplate: true }, true)).toBe('katalog.vlastiti');
		expect(vendorBlocked(base, false)).toBeNull();
	});

	it('API: izvori i vendoranje s potvrdom', async () => {
		const calls = stub(() => json({ commit: 'c1' }));
		await api.putCatalogSource('glavni', 'https://example.com/k.git', 'v1');
		await api.removeCatalogSource('glavni');
		const req = { allowDraft: true, expectedHead: 'h1', expectedCatalogCommit: 'c'.repeat(40), replaceCatalog: false };
		await api.vendorCatalogTemplate('glavni', 'demo', req);
		await api.pinCatalog('glavni', 'd'.repeat(40));
		expect(calls).toEqual([
			{ method: 'PUT', url: '/api/templates/catalogs/glavni', body: { url: 'https://example.com/k.git', ref: 'v1' } },
			{ method: 'DELETE', url: '/api/templates/catalogs/glavni', body: undefined },
			{ method: 'POST', url: '/api/templates/catalogs/glavni/entries/demo/vendor', body: req },
			{ method: 'POST', url: '/api/templates/catalogs/glavni/pin', body: { commit: 'd'.repeat(40) } }
		]);
	});
});

const CATALOG_COMMIT = '0123456789abcdef0123456789abcdef01234567';

describe('Postavke → Katalog', () => {
	const source = {
		name: 'glavni',
		url: 'https://example.com/k.git',
		ref: 'v2',
		pinnedCommit: CATALOG_COMMIT,
		commit: CATALOG_COMMIT,
		fetchedAt: '2026-11-09T10:00:00Z',
		error: null,
		movedTo: null,
		entries: [
			{ ...base, installedVersion: '1.0.0', installedFrom: 'glavni', updateAvailable: true },
			{ ...base, id: 'nacrt', name: 'Nacrt', status: 'draft', version: '0.1.0' },
			{ ...base, id: 'krivi', name: null, description: null, error: 'sha256 se ne podudara za compose.yml' },
			{ ...base, id: 'tudi', name: 'Tuđi', installedVersion: '0.9.0', installedFrom: 'drugi' }
		]
	};
	const moved = {
		...source,
		name: 'pomaknut',
		url: 'https://example.com/p.git',
		error: 'Tag v2 se pomaknuo: pinan je 0123456789ab, a sada pokazuje na 9999999999ab.',
		movedTo: '9'.repeat(40),
		entries: []
	};

	function route(method: string, url: string): Response | undefined {
		if (method === 'GET' && url === '/api/templates/catalogs') return json([source, moved]);
		if (method === 'GET' && url.endsWith('/diff')) {
			const id = url.split('/').at(-2);
			return json({
				catalog: 'glavni',
				id,
				installedVersion: '1.0.0',
				version: '1.1.0',
				status: id === 'nacrt' ? 'draft' : 'stable',
				head: 'h-diff',
				catalogCommit: CATALOG_COMMIT,
				sha256: { 'template.yml': 'a'.repeat(64), 'compose.yml': 'b'.repeat(64) },
				replacesCatalog: id === 'tudi' ? 'drugi' : null,
				backupHooks: id === 'demo' ? ['pre: docker compose exec -T web nginx -s quit'] : [],
				diff: '--- a/templates/demo/compose.yml\n+++ b/templates/demo/compose.yml\n-    image: nginx:1.27.0\n+    image: nginx:1.27.1\n'
			});
		}
		if (method === 'POST' && url.endsWith('/refresh')) return json({ jobId: 'job-1' });
		if (method === 'GET' && url === '/api/jobs/job-1')
			return json({ id: 'job-1', title: 't', status: 'ok', steps: [], log: '', startedAt: 'x', finishedAt: 'y' });
		if (method === 'POST' && url.endsWith('/pin')) return json({ commit: 'c3' });
		if (method === 'POST' && url.endsWith('/vendor')) return json({ commit: 'c2' });
		return undefined;
	}

	const vendorBody = (calls: Call[]) => calls.find((c) => c.url.endsWith('/vendor'))?.body;

	it('prikazuje nacrte kao „u pripremi“ i neispravne unose s razlogom', async () => {
		stub(route);
		render(Page);
		const nacrt = await screen.findByTestId('entry-nacrt');
		expect(nacrt).toHaveTextContent(t('katalog.uPripremi'));
		const krivi = screen.getByTestId('entry-krivi');
		expect(krivi).toHaveTextContent('sha256 se ne podudara za compose.yml');
		expect(within(krivi).queryByRole('button', { name: t('katalog.instaliraj') })).toBeNull();
	});

	it('nadogradnja pokazuje diff i šalje HEAD iz diffa tek nakon potvrde', async () => {
		const calls = stub(route);
		render(Page);
		const demo = await screen.findByTestId('entry-demo');
		await fireEvent.click(within(demo).getByRole('button', { name: t('katalog.nadogradi') }));
		const dialog = await screen.findByRole('dialog');
		expect(dialog).toHaveTextContent('+ image: nginx:1.27.1');
		expect(dialog).toHaveTextContent('- image: nginx:1.27.0');
		expect(calls.some((c) => c.url.endsWith('/vendor'))).toBe(false);

		expect(dialog).toHaveTextContent(CATALOG_COMMIT.slice(0, 12));
		// hookovi se izvode kao root na nodeu: istaknuti prije potvrde
		const hooks = within(dialog).getByTestId('vendor-hooks');
		expect(hooks).toHaveTextContent(t('katalog.hookovi'));
		expect(hooks).toHaveTextContent('pre: docker compose exec -T web nginx -s quit');

		await fireEvent.click(within(dialog).getByRole('button', { name: t('katalog.primijeni') }));
		await waitFor(() => expect(calls.some((c) => c.url.endsWith('/vendor'))).toBe(true));
		const vendor = calls.find((c) => c.url.endsWith('/vendor'))!;
		expect(vendor.url).toBe('/api/templates/catalogs/glavni/entries/demo/vendor');
		expect(vendor.body).toEqual({
			allowDraft: false,
			expectedHead: 'h-diff',
			expectedCatalogCommit: CATALOG_COMMIT,
			replaceCatalog: false
		});
	});

	it('zamjena predloška iz drugog kataloga traži izričitu potvrdu', async () => {
		const calls = stub(route);
		render(Page);
		const tudi = await screen.findByTestId('entry-tudi');
		await fireEvent.click(within(tudi).getByRole('button', { name: t('katalog.nadogradi') }));
		const dialog = await screen.findByRole('dialog');
		const apply = within(dialog).getByRole('button', { name: t('katalog.primijeni') });
		await waitFor(() => expect(apply).toBeDisabled());
		await fireEvent.click(within(dialog).getByLabelText(t('katalog.zamijeniKatalog', { katalog: 'drugi' })));
		expect(apply).not.toBeDisabled();
		await fireEvent.click(apply);
		await waitFor(() => expect(vendorBody(calls)).toBeDefined());
		expect(vendorBody(calls)).toMatchObject({ replaceCatalog: true });
	});

	it('osvježavanje je posao; pomaknuti tag se prihvaća izričito', async () => {
		const calls = stub(route);
		render(Page);
		const panel = (await screen.findByText(moved.error)).closest('fieldset') as HTMLElement;
		await fireEvent.click(within(panel).getByRole('button', { name: t('katalog.prihvatiCommit') }));
		const confirm = await screen.findByRole('alertdialog');
		expect(confirm).toHaveTextContent('9'.repeat(40));
		expect(calls.some((c) => c.url.endsWith('/pin'))).toBe(false);
		await fireEvent.click(within(confirm).getByRole('button', { name: t('katalog.prihvatiCommitDa') }));
		await waitFor(() => expect(calls.some((c) => c.url.endsWith('/pin'))).toBe(true));
		expect(calls.find((c) => c.url.endsWith('/pin'))!).toMatchObject({
			url: '/api/templates/catalogs/pomaknut/pin',
			body: { commit: '9'.repeat(40) }
		});
		// nakon pinanja slijedi osvježavanje kao posao, pa ponovno učitavanje
		await waitFor(() => expect(calls.some((c) => c.url === '/api/templates/catalogs/pomaknut/refresh')).toBe(true));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/jobs/job-1')).toBe(true));
	});

	it('nacrt se instalira tek uz izričito „koristi nacrt“', async () => {
		const calls = stub(route);
		render(Page);
		const nacrt = await screen.findByTestId('entry-nacrt');
		await fireEvent.click(within(nacrt).getByRole('button', { name: t('katalog.instaliraj') }));
		const dialog = await screen.findByRole('dialog');
		const apply = within(dialog).getByRole('button', { name: t('katalog.primijeni') });
		expect(apply).toBeDisabled();
		await fireEvent.click(within(dialog).getByLabelText(t('katalog.koristiNacrt')));
		expect(apply).not.toBeDisabled();
		await fireEvent.click(apply);
		await waitFor(() => expect(calls.some((c) => c.url.endsWith('/vendor'))).toBe(true));
		expect(vendorBody(calls)).toMatchObject({ allowDraft: true, expectedCatalogCommit: CATALOG_COMMIT });
	});
});

describe('čekanje posla', () => {
	it('signal prekida čekanje bez daljnjih upita', async () => {
		const calls = stub((m, u) =>
			u === '/api/jobs/j9'
				? json({ id: 'j9', title: 't', status: 'running', steps: [], log: '', startedAt: 'x', finishedAt: null })
				: undefined
		);
		const stop = new AbortController();
		const waiting = waitForJob('j9', 5, stop.signal);
		await waitFor(() => expect(calls.length).toBeGreaterThan(0));
		stop.abort();
		await expect(waiting).rejects.toMatchObject({ name: 'AbortError' });
		const n = calls.length;
		await new Promise((r) => setTimeout(r, 30));
		expect(calls.length).toBe(n);
	});
});
