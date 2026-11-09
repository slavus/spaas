import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { ContainerInfo, ServiceDetail } from '#lib/api.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));

const { default: BackupTab } = await import('./BackupTab.svelte');
const { default: RestoreDialog } = await import('./RestoreDialog.svelte');
const { default: SettingsPage } = await import('../../routes/settings/backup/+page.svelte');
const { backupForSave, initialDraft, setBackupLabel, treeText } = await import('./backup');

type Call = { method: string; url: string; body: unknown };
type Route = (method: string, url: string, body: unknown) => Response | undefined;

const json = (body: unknown, status = 200) =>
	new Response(body === null ? null : JSON.stringify(body), { status: body === null ? 204 : status });

function stub(route: Route): Call[] {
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

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

const COMPOSE = `services:
  web:
    image: n8nio/n8n:1.0
    volumes: ["./_data/web:/home/node/.n8n"]
    labels:
      spaas.backup: files   # aplikacija
  db:
    image: postgres:16
    labels:
      - spaas.backup=postgres
`;

const DETAIL: ServiceDetail = {
	spec: { name: 'demo', node: 'edge', backup: null },
	compose: COMPOSE,
	env: [],
	head: 'h1'
};

const CONTAINERS: ContainerInfo[] = [
	{ name: 'web', image: 'n8nio/n8n:1.0', backup: 'files', detected: 'files' },
	{ name: 'db', image: 'postgres:16', backup: 'postgres', detected: 'postgres' }
];

const PLAN = {
	service: 'demo',
	mode: 'full-stop',
	steps: [{ kind: 'stop', description: 'Zaustavljanje cijelog servisa', shell: 'docker compose stop' }],
	snapshotTree: ['manifest.json', 'config/compose.yml', 'data/web/'],
	node: 'edge',
	commit: 'h1',
	keepLocal: 3,
	stepsByMode: {
		online: [{ kind: 'dump', description: 'pg_dump svake baze u kontejneru db', shell: 'pg_dump' }],
		'app-stop': [],
		'full-stop': [{ kind: 'stop', description: 'Zaustavljanje cijelog servisa', shell: 'docker compose stop' }]
	},
	postHooks: []
};

function tabApi(put?: (body: unknown) => Response): Call[] {
	return stub((method, url, body) => {
		if (method === 'GET' && url === '/api/backup/target')
			return json({ type: 's3', url: 's3:https://h/b', defaults: { local: 3, daily: 7, weekly: 4, monthly: 6 }, offsiteInCluster: false });
		if (url === '/api/services/demo/backup-plan') return json(PLAN);
		if (url === '/api/services/demo/backups')
			return json([
				{ ts: '2026-11-10T03:00:00Z', status: 'ok', sizeBytes: 2048, durationSec: 12, commit: 'abcdef1234', location: 'both', verified: true }
			]);
		if (method === 'PUT' && url === '/api/services/demo') return put ? put(body) : json({ commit: 'c2', applied: true, applyError: null });
		if (method === 'GET' && url === '/api/services/demo') return json({ ...DETAIL, head: 'c2' });
		return undefined;
	});
}

const putBody = (calls: Call[]) =>
	calls.find((c) => c.method === 'PUT' && c.url === '/api/services/demo')?.body as {
		spec: { backup: Record<string, unknown> | null };
		compose: string;
		env: unknown;
		expectedHead: string;
	};

describe('kartica Backup', () => {
	it('klizači retencije imaju propisane raspone i šalju postavljene vrijednosti', async () => {
		const calls = tabApi();
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		const slider = (key: string) => screen.findByRole('slider', { name: t(key) });
		const local = await slider('backup.zadrziLokalno');
		const daily = await slider('backup.zadrziDnevno');
		const weekly = await slider('backup.zadrziTjedno');
		const monthly = await slider('backup.zadrziMjesecno');
		expect([local, daily, weekly, monthly].map((s) => [s.getAttribute('min'), s.getAttribute('max')])).toEqual([
			['1', '10'],
			['1', '30'],
			['0', '12'],
			['0', '24']
		]);
		// zadano iz cilja
		expect((local as HTMLInputElement).value).toBe('3');
		expect((daily as HTMLInputElement).value).toBe('7');

		await fireEvent.input(local, { target: { value: '9' } });
		await fireEvent.input(daily, { target: { value: '30' } });
		await fireEvent.input(weekly, { target: { value: '2' } });
		await fireEvent.input(monthly, { target: { value: '24' } });
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));

		await waitFor(() => expect(putBody(calls)).toBeDefined());
		const body = putBody(calls);
		expect(body.spec.backup).toEqual({ keep: { local: 9, daily: 30, weekly: 2, monthly: 24 } });
		expect(body.compose).toBe(COMPOSE);
		expect(body.env).toBeNull();
		expect(body.expectedHead).toBe('h1');
	});

	it('promjena strategije mijenja samo labelu u composeu', async () => {
		const calls = tabApi();
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		const select = await screen.findByRole('combobox', { name: t('backup.strategijaZa', { kontejner: 'db' }) });
		expect(within(select).getByRole('option', { name: `postgres ${t('backup.prepoznato')}` })).toBeInTheDocument();
		await fireEvent.change(select, { target: { value: 'none' } });
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));
		await waitFor(() => expect(putBody(calls)).toBeDefined());
		expect(putBody(calls).compose).toBe(COMPOSE.replace('spaas.backup=postgres', 'spaas.backup=none'));
		expect(putBody(calls).spec.backup).toBeNull();
	});

	it('409 SERVICE_BUSY tijekom vraćanja prikazuje poruku kontrolera', async () => {
		tabApi(() => json({ code: 'SERVICE_BUSY', error: 'Servis demo je zauzet: vraćanje backupa u tijeku' }, 409));
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		await fireEvent.click(await screen.findByRole('radio', { name: new RegExp(t('backup.nacini.online.naslov')) }));
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));
		expect(await screen.findByRole('alert')).toHaveTextContent('vraćanje backupa u tijeku');
		expect(screen.getByRole('alert')).not.toHaveTextContent(t('greska.konflikt'));
	});
});

describe('dijalog vraćanja', () => {
	function restoreApi(onRestore?: (body: unknown) => Response): Call[] {
		return stub((method, url, body) => {
			if (url === '/api/services/demo/restore/plan') return json({ steps: ['Zaustavljanje servisa demo'], warnings: [] });
			if (url === '/api/services/demo/restore') return onRestore ? onRestore(body) : json({ jobId: 'j1' });
			return undefined;
		});
	}

	const props = { service: 'demo', node: 'edge', nodes: ['edge', 'n2'], ts: '2026-11-10T03:00:00Z', onclose: vi.fn() };

	it('vraćanje preko postojećeg traži upis imena servisa', async () => {
		const calls = restoreApi();
		render(RestoreDialog, props);
		expect(await screen.findByText('Zaustavljanje servisa demo')).toBeInTheDocument();
		const go = screen.getByRole('button', { name: t('vracanje.vrati') });
		expect(go).toBeDisabled();
		const confirm = screen.getByRole('textbox', { name: t('vracanje.potvrdaPolje') });
		await fireEvent.input(confirm, { target: { value: 'dem' } });
		expect(go).toBeDisabled();
		await fireEvent.input(confirm, { target: { value: 'demo' } });
		expect(go).toBeEnabled();
		await fireEvent.click(go);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j1'));
		const post = calls.find((c) => c.url === '/api/services/demo/restore');
		expect(post?.body).toEqual({ ts: '2026-11-10T03:00:00Z', scope: 'all', target: 'inplace', copyNode: null, confirmName: 'demo' });
	});

	it('kopija ne traži potvrdu, nudi node servisa i prikazuje 422 kontrolera', async () => {
		const calls = restoreApi(() => json({ error: 'Kopija se zasad može napraviti samo na nodeu servisa (edge)' }, 422));
		render(RestoreDialog, props);
		await fireEvent.click(await screen.findByRole('radio', { name: t('vracanje.kaoKopija') }));
		const node = screen.getByRole('combobox', { name: t('vracanje.nodeKopije') }) as HTMLSelectElement;
		expect(node.value).toBe('edge');
		expect(screen.queryByRole('textbox', { name: t('vracanje.potvrdaPolje') })).toBeNull();
		await fireEvent.change(node, { target: { value: 'n2' } });
		const go = screen.getByRole('button', { name: t('vracanje.vrati') });
		await waitFor(() => expect(go).toBeEnabled());
		await fireEvent.click(go);
		expect(await screen.findByRole('alert')).toHaveTextContent('samo na nodeu servisa (edge)');
		const post = calls.find((c) => c.url === '/api/services/demo/restore');
		expect(post?.body).toMatchObject({ target: 'copy', copyNode: 'n2' });
		expect(goto).not.toHaveBeenCalled();
	});
});

describe('postavke backupa', () => {
	const SECRET = 'S3CR3T-vrijednost-1234';

	function settingsApi(): Call[] {
		return stub((method, url) => {
			if (url === '/api/backup/target' && method === 'GET')
				return json({ type: 's3', url: 's3:https://s3.example/b', defaults: { local: 3, daily: 7, weekly: 4, monthly: 6 }, offsiteInCluster: false });
			if (url === '/api/backup/target' && method === 'PUT') return json({ commit: 'c1' });
			if (url === '/api/nodes') return json([{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [] }]);
			if (url === '/api/nodes/edge/backup-credentials' && method === 'GET') return json({ keys: ['AWS_ACCESS_KEY_ID'] });
			if (url === '/api/nodes/edge/backup-credentials' && method === 'PUT')
				return json({ commit: 'c2', keys: ['AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY'] });
			if (url === '/api/backup/admin-credentials' && method === 'GET') return json({ keys: [] });
			return undefined;
		});
	}

	it('vjerodajnice se šalju, ali nikad ne prikazuju: samo imena ključeva', async () => {
		const calls = settingsApi();
		render(SettingsPage);
		const form = await screen.findByRole('group', { name: t('postavke.vjerodajniceNoda', { node: 'edge' }) });
		expect(form).toHaveTextContent('AWS_ACCESS_KEY_ID');
		const inputs = within(form).getAllByLabelText(/AWS_/) as HTMLInputElement[];
		expect(inputs.every((i) => i.type === 'password' && i.value === '')).toBe(true);
		for (const i of inputs) await fireEvent.input(i, { target: { value: SECRET } });
		await fireEvent.click(within(form).getByRole('button', { name: t('postavke.spremiVjerodajnice') }));

		await waitFor(() => expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/nodes/edge/backup-credentials')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT' && c.url === '/api/nodes/edge/backup-credentials');
		expect(put?.body).toEqual({ env: { AWS_ACCESS_KEY_ID: SECRET, AWS_SECRET_ACCESS_KEY: SECRET } });
		await waitFor(() => expect(form).toHaveTextContent('AWS_SECRET_ACCESS_KEY'));
		// nakon spremanja vrijednosti se ne vraćaju u polja niti se igdje prikazuju
		const after = within(form).getAllByLabelText(/AWS_/) as HTMLInputElement[];
		expect(after.every((i) => i.value === '')).toBe(true);
		expect(document.body.innerHTML).not.toContain(SECRET);
		expect([...document.querySelectorAll('input')].some((i) => i.value === SECRET)).toBe(false);
	});

	it('zadana retencija šalje vrijednosti klizača uz postojeći cilj', async () => {
		const calls = settingsApi();
		render(SettingsPage);
		const weekly = await screen.findByRole('slider', { name: t('backup.zadrziTjedno') });
		expect([weekly.getAttribute('min'), weekly.getAttribute('max')]).toEqual(['0', '12']);
		await fireEvent.input(weekly, { target: { value: '10' } });
		await fireEvent.click(screen.getByRole('button', { name: t('postavke.spremiRetenciju') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/backup/target')).toBe(true));
		expect(calls.find((c) => c.method === 'PUT' && c.url === '/api/backup/target')?.body).toEqual({
			type: 's3',
			url: 's3:https://s3.example/b',
			defaults: { local: 3, daily: 7, weekly: 10, monthly: 6 },
			offsiteInCluster: false
		});
	});

	it('cilj u istom klasteru upozorava da nije offsite', async () => {
		settingsApi();
		render(SettingsPage);
		const box = await screen.findByRole('checkbox', { name: t('postavke.uKlasteru') });
		expect(screen.queryByText(t('postavke.nijeOffsite'))).toBeNull();
		await fireEvent.click(box);
		expect(screen.getByText(t('postavke.nijeOffsite'))).toBeInTheDocument();
	});
});

describe('pomoćne funkcije', () => {
	it('setBackupLabel mijenja samo zadani kontejner i čuva komentare', () => {
		const out = setBackupLabel(COMPOSE, 'web', 'none');
		expect(out).toBe(COMPOSE.replace('spaas.backup: files   # aplikacija', 'spaas.backup: none   # aplikacija'));
		expect(setBackupLabel(COMPOSE, 'nema', 'none')).toBeNull();
		expect(setBackupLabel('services:\n  web:\n    labels: {spaas.backup: files}\n', 'web', 'none')).toBeNull();
		const sqlite = 'services:\n  app:\n    labels:\n      spaas.backup.sqlite: /data/db.sqlite\n      spaas.backup: sqlite\n';
		expect(setBackupLabel(sqlite, 'app', 'files')).toBe(sqlite.replace('spaas.backup: sqlite', 'spaas.backup: files'));
	});

	it('backupForSave bez promjene zadržava app.yml kakav jest', () => {
		const d = initialDraft(null, CONTAINERS, { local: 3, daily: 7, weekly: 4, monthly: 6 });
		expect(d.verify).toBe(true);
		expect(backupForSave(null, d, d)).toBeNull();
		expect(backupForSave(null, { ...d, verify: false, pre: 'a\n\n b ' }, d)).toEqual({ verify: 'off', pre: ['a', 'b'] });
	});

	it('treeText crta stablo snimke', () => {
		expect(treeText('/backups/demo/<ts>', ['manifest.json', 'config/app.yml', 'data/web/'])).toBe(
			'/backups/demo/<ts>/\n├── manifest.json\n├── config/\n│   └── app.yml\n└── data/\n    └── web/'
		);
	});
});
