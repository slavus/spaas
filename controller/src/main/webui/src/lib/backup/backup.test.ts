import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { ContainerInfo, ServiceDetail } from '#lib/api.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));

const { default: BackupTab } = await import('./BackupTab.svelte');
const { default: RestoreDialog } = await import('./RestoreDialog.svelte');
const { default: SettingsPage } = await import('../../routes/settings/backup/+page.svelte');
const { default: BackupsPage } = await import('../../routes/backups/+page.svelte');
const { backupForSave, initialDraft, setBackupLabel, treeText } = await import('./backup');

const KEEP = { local: 3, daily: 7, weekly: 4, monthly: 6 };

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
		if (method === 'GET' && url === '/api/services')
			return json([{ name: 'demo', node: 'edge', domain: null, state: 'ok', containers: CONTAINERS }]);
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
		// web nije baza, pa zadana provjera (servis ima bazu) ostaje ista i app.yml se ne dira
		const web = screen.getByRole('combobox', { name: t('backup.strategijaZa', { kontejner: 'web' }) });
		await fireEvent.change(web, { target: { value: 'none' } });
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));
		await waitFor(() => expect(putBody(calls)).toBeDefined());
		expect(putBody(calls).compose).toBe(COMPOSE.replace('spaas.backup: files   #', 'spaas.backup: none   #'));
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

	it('kvačica provjere ostaje istinita kad baza prestane biti baza', async () => {
		const calls = tabApi();
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		const select = await screen.findByRole('combobox', { name: t('backup.strategijaZa', { kontejner: 'db' }) });
		expect(screen.getByRole('checkbox', { name: new RegExp(t('backup.provjeraOpis')) })).toBeChecked();
		await fireEvent.change(select, { target: { value: 'none' } });
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));
		await waitFor(() => expect(putBody(calls)).toBeDefined());
		expect(putBody(calls).spec.backup).toEqual({ verify: 'weekly' });
	});

	it('spremanje uspije, a ponovno učitavanje ne: prikazuje se kao spremljeno', async () => {
		tabApi();
		vi.stubGlobal(
			'fetch',
			vi.fn(async (url: string, init?: RequestInit) => {
				const method = init?.method ?? 'GET';
				if (method === 'PUT') return json({ commit: 'c2abcdef', applied: true, applyError: null });
				if (url === '/api/services/demo') return json({ error: 'repo nedostupan' }, 500);
				if (url === '/api/backup/target') return json(null);
				if (url === '/api/services/demo/backup-plan') return json(PLAN);
				if (url === '/api/services/demo/backups') return json([]);
				return json({});
			})
		);
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		await fireEvent.click(await screen.findByRole('radio', { name: new RegExp(t('backup.nacini.online.naslov')) }));
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));
		expect(await screen.findByRole('status')).toHaveTextContent(t('spremanje.uspjeh', { commit: 'c2abcde' }));
		expect(await screen.findByRole('alert')).toHaveTextContent(t('backup.osvjezavanjePalo'));
		expect(screen.getByRole('alert')).not.toHaveTextContent(t('greska.opcenito', { poruka: '' }).trim());
	});

	it('409 konflikt nudi učitavanje nove verzije i zadržava nacrt', async () => {
		let puts = 0;
		const calls = tabApi(() =>
			++puts === 1
				? json({ error: 'pomaknuto', currentHead: 'h2' }, 409)
				: json({ commit: 'c3', applied: true, applyError: null })
		);
		const onsaved = vi.fn();
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved });
		const local = await screen.findByRole('slider', { name: t('backup.zadrziLokalno') });
		await fireEvent.input(local, { target: { value: '9' } });
		await fireEvent.click(screen.getByRole('button', { name: t('backup.spremiPlan') }));
		await fireEvent.click(await screen.findByRole('button', { name: t('servis.ucitajNovo') }));
		await waitFor(() => expect(onsaved).toHaveBeenCalledWith(expect.objectContaining({ head: 'c2' })));
		expect((screen.getByRole('slider', { name: t('backup.zadrziLokalno') }) as HTMLInputElement).value).toBe('9');
		expect(screen.queryByRole('button', { name: t('servis.ucitajNovo') })).toBeNull();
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

	it('kopija na drugi node ne traži potvrdu i vodi na posao', async () => {
		const calls = restoreApi();
		render(RestoreDialog, props);
		await fireEvent.click(await screen.findByRole('radio', { name: t('vracanje.kaoKopija') }));
		const node = screen.getByRole('combobox', { name: t('vracanje.nodeKopije') }) as HTMLSelectElement;
		expect(node.value).toBe('edge');
		expect(screen.queryByRole('textbox', { name: t('vracanje.potvrdaPolje') })).toBeNull();
		expect(screen.queryByText(t('vracanje.drugiNode'))).toBeNull();
		await fireEvent.change(node, { target: { value: 'n2' } });
		expect(screen.getByText(t('vracanje.drugiNode'))).toBeInTheDocument();
		const go = screen.getByRole('button', { name: t('vracanje.vrati') });
		await waitFor(() => expect(go).toBeEnabled());
		await fireEvent.click(go);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j1'));
		const post = calls.find((c) => c.url === '/api/services/demo/restore');
		expect(post?.body).toMatchObject({ target: 'copy', copyNode: 'n2' });
	});

	it('kopija prikazuje 422 kontrolera (npr. bez offsite cilja)', async () => {
		restoreApi(() => json({ error: 'Kopija na drugom nodeu traži offsite cilj backupa' }, 422));
		render(RestoreDialog, props);
		await fireEvent.click(await screen.findByRole('radio', { name: t('vracanje.kaoKopija') }));
		await fireEvent.change(screen.getByRole('combobox', { name: t('vracanje.nodeKopije') }), { target: { value: 'n2' } });
		const go = screen.getByRole('button', { name: t('vracanje.vrati') });
		await waitFor(() => expect(go).toBeEnabled());
		await fireEvent.click(go);
		expect(await screen.findByRole('alert')).toHaveTextContent('traži offsite cilj');
		expect(goto).not.toHaveBeenCalled();
	});

	it('fokus ulazi u dijalog i Tab ne izlazi iz njega', async () => {
		restoreApi();
		render(RestoreDialog, props);
		const dialog = await screen.findByRole('dialog');
		await waitFor(() => expect(dialog.contains(document.activeElement)).toBe(true));
		const cancel = within(dialog).getAllByRole('button', { name: t('potvrda.odustani') }).at(-1)!;
		cancel.focus();
		await fireEvent.keyDown(cancel, { key: 'Tab' });
		expect(dialog.contains(document.activeElement)).toBe(true);
		expect(document.activeElement).not.toBe(cancel);
		const first = document.activeElement as HTMLElement;
		await fireEvent.keyDown(first, { key: 'Tab', shiftKey: true });
		expect(document.activeElement).toBe(cancel);
	});
});

describe('postavke backupa', () => {
	const SECRET = 'S3CR3T-vrijednost-1234';

	function settingsApi(): Call[] {
		return stub((method, url) => {
			if (url === '/api/backup/target' && method === 'GET')
				return json({ type: 's3', url: 's3:https://s3.example/b', defaults: { local: 3, daily: 7, weekly: 4, monthly: 6 }, offsiteInCluster: false });
			if (url === '/api/backup/target' && method === 'PUT') return json({ commit: 'c1', jobId: 'jt' });
			if (url === '/api/backup/target/probe') return json({ fingerprint: 'SHA256:sbx', hostKey: 'ssh-ed25519 AAAAsbx' });
			if (url === '/api/backup/node-credentials') return json({ edge: ['AWS_ACCESS_KEY_ID'] });
			if (url === '/api/nodes') return json([{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [] }]);
			if (url === '/api/nodes/edge/backup-credentials' && method === 'PUT')
				return json({ commit: 'c2', keys: ['AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY'], jobId: 'jc' });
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

	it('vjerodajnice za čitanje (kopija na drugi node, premještanje) se samo upisuju', async () => {
		const calls = stub((method, url) => {
			if (url === '/api/backup/reader-credentials' && method === 'PUT')
				return json({ commit: 'c3', keys: ['AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY'] });
			if (url === '/api/backup/reader-credentials') return json({ keys: [] });
			if (url === '/api/backup/target' && method === 'GET')
				return json({ type: 's3', url: 's3:https://s3.example/b', defaults: { local: 3, daily: 7, weekly: 4, monthly: 6 }, offsiteInCluster: false });
			if (url === '/api/backup/node-credentials') return json({});
			if (url === '/api/nodes') return json([]);
			if (url === '/api/backup/admin-credentials') return json({ keys: [] });
			return undefined;
		});
		render(SettingsPage);
		const form = await screen.findByRole('group', { name: t('postavke.citacVjerodajnice') });
		expect(screen.getByText(t('postavke.citacOpis'))).toBeInTheDocument();
		const inputs = within(form).getAllByLabelText(/AWS_/) as HTMLInputElement[];
		for (const i of inputs) await fireEvent.input(i, { target: { value: SECRET } });
		await fireEvent.click(within(form).getByRole('button', { name: t('postavke.spremiVjerodajnice') }));

		await waitFor(() =>
			expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/backup/reader-credentials')).toBe(true)
		);
		expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/backup/admin-credentials')).toBe(false);
		expect(document.body.innerHTML).not.toContain(SECRET);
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

	it('vjerodajnice svih nodeova jednim zahtjevom; spremanje vodi na posao instalacije', async () => {
		const calls = settingsApi();
		render(SettingsPage);
		const form = await screen.findByRole('group', { name: t('postavke.vjerodajniceNoda', { node: 'edge' }) });
		expect(calls.filter((c) => c.url.startsWith('/api/nodes/') && c.method === 'GET')).toHaveLength(0);
		expect(calls.some((c) => c.url === '/api/backup/node-credentials')).toBe(true);
		for (const i of within(form).getAllByLabelText(/AWS_/)) await fireEvent.input(i, { target: { value: 'v' } });
		await fireEvent.click(within(form).getByRole('button', { name: t('postavke.spremiVjerodajnice') }));
		expect(await within(form).findByRole('link', { name: t('posao.otvori') })).toHaveAttribute('href', '/jobs/jc');
	});

	it('SFTP: cilj se sprema tek uz potvrđeni otisak host ključa', async () => {
		const calls = settingsApi();
		render(SettingsPage);
		const group = await screen.findByRole('radiogroup', { name: t('postavke.tip') });
		expect(within(group).getAllByRole('radio').map((r) => (r as HTMLInputElement).value)).toEqual(['s3', 'rest', 'sftp']);
		await fireEvent.click(within(group).getByRole('radio', { name: t('postavke.tipovi.sftp') }));
		await fireEvent.input(screen.getByLabelText(new RegExp(t('postavke.adresa'))), {
			target: { value: 'sftp:u1@u1.your-storagebox.de:/spaas' }
		});
		// upozorenje: SFTP nema odvojena prava (ransomware)
		expect(screen.getByText(t('postavke.sftpBezRazdvajanja'))).toBeInTheDocument();
		const save = screen.getByRole('button', { name: t('postavke.spremiCilj') });
		expect(save).toBeDisabled();
		await fireEvent.click(screen.getByRole('button', { name: t('postavke.sftpProba') }));
		expect(await screen.findByText('SHA256:sbx')).toBeInTheDocument();
		expect(save).toBeDisabled();
		await fireEvent.click(screen.getByRole('checkbox', { name: t('postavke.sftpPotvrdi') }));
		expect(save).toBeEnabled();
		await fireEvent.click(save);
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/backup/target')).toBe(true));
		expect(calls.find((c) => c.url === '/api/backup/target/probe')?.body).toEqual({ url: 'sftp:u1@u1.your-storagebox.de:/spaas' });
		expect(calls.find((c) => c.method === 'PUT' && c.url === '/api/backup/target')?.body).toMatchObject({
			type: 'sftp',
			url: 'sftp:u1@u1.your-storagebox.de:/spaas',
			sftpHostKey: 'ssh-ed25519 AAAAsbx'
		});
		expect(await screen.findByRole('link', { name: t('posao.otvori') })).toHaveAttribute('href', '/jobs/jt');
	});

	it('SFTP cilj: umjesto vjerodajnica javni SSH ključevi backupa nodeova', async () => {
		stub((method, url) => {
			if (url === '/api/backup/target')
				return json({
					type: 'sftp',
					url: 'sftp:u1@u1.your-storagebox.de:/spaas',
					defaults: { local: 3, daily: 7, weekly: 4, monthly: 6 },
					offsiteInCluster: false,
					sftpHostKey: 'ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHAdmwirgr/SokIrqi1GakbgKU4Nz+2l89YjW0Vc9Pgf'
				});
			if (url === '/api/nodes')
				return json([
					{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [], backupSshKey: 'ssh-ed25519 AAAAnode spaas-backup@edge' },
					{ name: 'n2', address: '10.0.0.2', edge: false, basePath: null, services: [] }
				]);
			if (url === '/api/backup/node-credentials') return json({ edge: [], n2: [] });
			if (url === '/api/backup/admin-credentials') return json({ keys: [] });
			return undefined;
		});
		render(SettingsPage);
		expect(await screen.findByText('ssh-ed25519 AAAAnode spaas-backup@edge')).toBeInTheDocument();
		expect(screen.getByText(t('postavke.sftpKljucaNema'))).toBeInTheDocument();
		// potvrđeni host ključ cilja prikazan je kao SHA256 otisak (isti kao pri potvrdi)
		expect(
			await screen.findByText(t('postavke.sftpOtisakSpremljen', { otisak: 'SHA256:BqOVJpICXTDDkQdbgJN03FWvqZQtI2dcC8QWNha/U5M' }))
		).toBeInTheDocument();
		expect(screen.queryByRole('group', { name: t('postavke.vjerodajniceNoda', { node: 'edge' }) })).toBeNull();
	});

	it('cilj u istom klasteru upozorava da nije offsite', async () => {
		settingsApi();
		render(SettingsPage);
		const box = await screen.findByRole('checkbox', { name: t('postavke.uKlasteru') });
		expect(screen.queryByText(t('postavke.nijeOffsite'))).toBeNull();
		await fireEvent.click(box);
		expect(screen.getByText(t('postavke.nijeOffsite'))).toBeInTheDocument();
	});

	it('prune traži potvrdu u stranici prije pokretanja', async () => {
		const calls = settingsApi();
		render(SettingsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('postavke.prune') }));
		expect(calls.some((c) => c.url === '/api/backup/maintenance/prune')).toBe(false);
		expect(screen.getByText(t('postavke.pruneUpozorenje'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('postavke.pruneDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/backup/maintenance/prune')).toBe(true));
	});
});

describe('stranica Backupi', () => {
	it('boja upozorenja dolazi iz težine, ne iz teksta poruke', async () => {
		stub((method, url) => {
			if (url === '/api/backups')
				return json([
					{
						service: 'demo',
						node: 'edge',
						lastStatus: 'ok',
						lastTs: null,
						lastOkTs: null,
						snapshots: 0,
						offsite: false,
						attention: ['restic check nije uspio', 'neka poruka'],
						issues: [
							{ kind: 'backup-late', severity: 'warn', message: 'restic check nije uspio' },
							{ kind: 'verify-failed', severity: 'error', message: 'neka poruka' }
						],
						backup: null,
						verify: true
					}
				]);
			if (url === '/api/services') return json([]);
			if (url === '/api/backup/target') return json(null);
			return undefined;
		});
		render(BackupsPage);
		const late = (await screen.findByText('restic check nije uspio')).closest('.att')!;
		const failed = screen.getByText('neka poruka').closest('.att')!;
		expect(late.querySelector('.led')).toHaveClass('warn');
		expect(failed.querySelector('.led')).toHaveClass('err');
	});

	it('preskočen backup (vraćanje u tijeku) izgleda drukčije od servisa bez backupa', async () => {
		const row = (service: string, lastStatus: string | null) => ({
			service,
			node: 'edge',
			lastStatus,
			lastTs: lastStatus ? '2026-11-09T08:00:00Z' : null,
			lastOkTs: null,
			snapshots: 0,
			offsite: false,
			attention: [],
			issues: [],
			backup: null,
			verify: false
		});
		stub((method, url) => {
			if (url === '/api/backups') return json([row('preskocen', 'skipped'), row('nikad', null)]);
			if (url === '/api/services') return json([]);
			if (url === '/api/backup/target') return json(null);
			return undefined;
		});
		render(BackupsPage);
		const skipped = (await screen.findByRole('link', { name: 'preskocen' })).closest('tr')!;
		const never = screen.getByRole('link', { name: 'nikad' }).closest('tr')!;
		expect(skipped.querySelector('.led')).toHaveClass('skip');
		expect(skipped.querySelector('.led')).not.toHaveClass('off');
		expect(skipped).toHaveTextContent(t('backupi.preskocen'));
		expect(never.querySelector('.led')).toHaveClass('off');
		expect(never).not.toHaveTextContent(t('backupi.preskocen'));
	});
});

describe('povod snimke, sažetak 24 h, isključen cilj', () => {
	const summary = (over: Record<string, unknown> = {}) => ({
		service: 'demo',
		node: 'edge',
		lastStatus: 'ok',
		lastTs: '2026-11-10T03:00:00Z',
		lastOkTs: '2026-11-10T03:00:00Z',
		snapshots: 1,
		offsite: false,
		attention: [],
		issues: [],
		backup: null,
		verify: false,
		state: { state: 'ok', percent: null },
		...over
	});

	it('tablica snimki prikazuje povod i način, a stare snimke bez njih crticu', async () => {
		stub((method, url) => {
			if (method === 'GET' && url === '/api/backup/target') return json(null);
			if (url === '/api/services/demo/backup-plan') return json(PLAN);
			if (url === '/api/services/demo/backups')
				return json([
					{ ts: '2026-11-10T03:00:00Z', status: 'ok', sizeBytes: 2048, durationSec: 12, commit: 'abcdef1234', location: 'local', verified: false, reason: 'manual', mode: 'app-stop' },
					{ ts: '2026-11-09T03:00:00Z', status: 'ok', sizeBytes: 1024, durationSec: 9, commit: 'abcdef1234', location: 'local', verified: false, reason: null, mode: null }
				]);
			return undefined;
		});
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		const head = await screen.findByRole('columnheader', { name: t('backup.povod') });
		expect(head).toBeInTheDocument();
		expect(screen.getByRole('columnheader', { name: t('backup.nacin') })).toBeInTheDocument();
		const rows = within(head.closest('table')!).getAllByRole('row');
		expect(rows[1]).toHaveTextContent(t('backup.povodi.manual'));
		expect(rows[1]).toHaveTextContent('app-stop');
		expect(rows[2]).not.toHaveTextContent(t('backup.povodi.manual'));
	});

	it('snimke prije nadogradnje i premještanja: povod i tag glavnog kontejnera u stupcu Image', async () => {
		stub((method, url) => {
			if (method === 'GET' && url === '/api/backup/target') return json(null);
			if (url === '/api/services/demo/backup-plan') return json(PLAN);
			if (url === '/api/services/demo/backups')
				return json([
					{ ts: '2026-11-10T03:00:00Z', status: 'ok', sizeBytes: 2048, durationSec: 12, commit: 'abcdef1234', location: 'local', verified: false, reason: 'upgrade', mode: 'full-stop', images: { db: 'postgres:16', web: 'n8nio/n8n:1.0' } },
					{ ts: '2026-11-09T03:00:00Z', status: 'ok', sizeBytes: 1024, durationSec: 9, commit: 'abcdef1234', location: 'local', verified: false, reason: 'move', mode: 'full-stop', images: {} }
				]);
			return undefined;
		});
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		const head = await screen.findByRole('columnheader', { name: t('backup.povod') });
		const table = head.closest('table')!;
		expect(within(table).getByRole('columnheader', { name: t('backup.snimkaImage') })).toBeInTheDocument();
		const rows = within(table).getAllByRole('row');
		expect(rows[1]).toHaveTextContent('prije nadogradnje');
		expect(rows[1]).toHaveTextContent('1.0');
		expect(rows[1]).not.toHaveTextContent('postgres:16');
		expect(rows[2]).toHaveTextContent('prije premještanja');
	});

	it('neuspjeli pokušaj je jasno označen, s povodom i načinom kad su poznati', async () => {
		stub((method, url) => {
			if (method === 'GET' && url === '/api/backup/target') return json(null);
			if (url === '/api/services/demo/backup-plan') return json(PLAN);
			if (url === '/api/services/demo/backups')
				return json([
					{ ts: '2026-11-10T08:00:00Z', status: 'failed', sizeBytes: 0, durationSec: 3, commit: null, location: 'local', verified: false, reason: 'manual', mode: 'online' },
					{ ts: '2026-11-09T08:00:00Z', status: 'failed', sizeBytes: 0, durationSec: 3, commit: null, location: 'local', verified: false, reason: null, mode: null }
				]);
			return undefined;
		});
		render(BackupTab, { service: 'demo', detail: DETAIL, containers: CONTAINERS, onsaved: vi.fn() });
		const head = await screen.findByRole('columnheader', { name: t('backup.povod') });
		const rows = within(head.closest('table')!).getAllByRole('row');
		expect(rows[1]).toHaveTextContent(t('backup.neuspjeliPokusaj'));
		expect(rows[1]).toHaveTextContent(t('backup.povodi.manual'));
		expect(rows[1]).toHaveTextContent('online');
		// stara skripta: bez povoda, ali i dalje jasno neuspjeli pokušaj, ne crtica
		expect(rows[2]).toHaveTextContent(t('backup.neuspjeliPokusaj'));
	});

	it('meta pokazuje zadnja 24 h, backup u tijeku s postotkom i redak generički', async () => {
		stub((method, url) => {
			if (url === '/api/backups')
				return json([
					summary({ service: 'a', state: { state: 'running', percent: 42 } }),
					summary({ service: 'b', state: { state: 'running', percent: null } }),
					summary({ service: 'c' })
				]);
			if (url === '/api/backups/last24h') return json({ ok: 5, failed: 2 });
			if (url === '/api/services') return json([]);
			if (url === '/api/backup/target') return json(null);
			return undefined;
		});
		render(BackupsPage);
		expect(await screen.findByText(t('backupi.zadnja24', { ok: 5, failed: 2 }))).toBeInTheDocument();
		const a = screen.getByRole('link', { name: 'a' }).closest('tr')!;
		const b = screen.getByRole('link', { name: 'b' }).closest('tr')!;
		const c = screen.getByRole('link', { name: 'c' }).closest('tr')!;
		expect(a).toHaveTextContent(t('backupi.utijekuPct', { n: 42 }));
		expect(b).toHaveTextContent(t('backupi.utijeku'));
		expect(b).not.toHaveTextContent('%');
		expect(c).not.toHaveTextContent(t('backupi.utijeku'));
		expect(screen.getByText(t('backupi.tablica.generic.naziv'))).toBeInTheDocument();
	});

	it('bez sažetka (greška čitanja) stranica se i dalje prikazuje', async () => {
		stub((method, url) => {
			if (url === '/api/backups') return json([summary()]);
			if (url === '/api/backups/last24h') return json({ error: 'x' }, 500);
			if (url === '/api/services') return json([]);
			if (url === '/api/backup/target') return json(null);
			return undefined;
		});
		render(BackupsPage);
		expect(await screen.findByRole('link', { name: 'demo' })).toBeInTheDocument();
		expect(screen.queryByText(/24 h/)).toBeNull();
	});

	it('isključivanje offsitea traži potvrdu, šalje DELETE i vraća stranicu u stanje bez cilja', async () => {
		let removed = false;
		const calls = stub((method, url) => {
			if (url === '/api/backup/target' && method === 'GET')
				return removed
					? json(null)
					: json({ type: 's3', url: 's3:https://s3.example/b', defaults: KEEP, offsiteInCluster: false });
			if (url === '/api/backup/target' && method === 'DELETE') {
				removed = true;
				return json({ commit: 'c9', jobId: 'jt' });
			}
			if (url === '/api/nodes') return json([]);
			if (url === '/api/backup/node-credentials') return json({});
			if (url === '/api/backup/admin-credentials') return json({ keys: [] });
			return undefined;
		});
		render(SettingsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('postavke.iskljuci') }));
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		expect(screen.getByText(t('postavke.iskljuciOpis'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('postavke.iskljuciDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.url === '/api/backup/target')).toBe(true));
		expect(await screen.findByText(t('postavke.bezCilja'))).toBeInTheDocument();
		expect(screen.queryByRole('button', { name: t('postavke.iskljuci') })).toBeNull();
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
		const d = initialDraft(null, CONTAINERS, KEEP);
		expect(d.verify).toBe(true);
		expect(backupForSave(null, d, d, KEEP)).toBeNull();
		expect(backupForSave(null, { ...d, verify: false, pre: 'a\n\n b ' }, d, KEEP)).toEqual({ verify: 'off', pre: ['a', 'b'] });
	});

	it('backupForSave: provjera se zapisuje kad se razlikuje od zadane za nove strategije', () => {
		const d = initialDraft(null, CONTAINERS, KEEP);
		// baza više nije baza, a kvačica ostaje: zadano bi bilo isključeno, pa se zapisuje izričito
		const noDb = { ...d, strategies: { web: 'files', db: 'none' } };
		expect(backupForSave(null, noDb, d, KEEP)).toEqual({ verify: 'weekly' });
		// kvačica prati novu zadanu vrijednost: ništa se ne zapisuje
		expect(backupForSave(null, { ...noDb, verify: false }, d, KEEP)).toBeNull();
		// izričita vrijednost u app.yml ostaje dok je korisnik ne promijeni
		const explicit = initialDraft({ verify: 'weekly' }, CONTAINERS, KEEP);
		expect(backupForSave({ verify: 'weekly' }, { ...explicit, strategies: noDb.strategies }, explicit, KEEP)).toEqual({
			verify: 'weekly'
		});
	});

	it('backupForSave: promjena jednog klizača ne prikiva zadane offsite vrijednosti', () => {
		const d = initialDraft(null, CONTAINERS, KEEP);
		expect(backupForSave(null, { ...d, keep: { ...d.keep, local: 9 } }, d, KEEP)).toEqual({
			keep: { local: 9, daily: 0, weekly: 0, monthly: 0 }
		});
		expect(backupForSave(null, { ...d, keep: { ...d.keep, weekly: 8 } }, d, KEEP)).toEqual({
			keep: { local: 3, daily: 0, weekly: 8, monthly: 0 }
		});
		// izričito zapisana vrijednost ostaje izričita i kad je jednaka zadanoj
		const orig = { keep: { local: 3, daily: 7, weekly: 0, monthly: 0 } };
		const e = initialDraft(orig, CONTAINERS, KEEP);
		expect(backupForSave(orig, { ...e, keep: { ...e.keep, local: 5 } }, e, KEEP)).toEqual({
			keep: { local: 5, daily: 7, weekly: 0, monthly: 0 }
		});
	});

	it('setBackupLabel gleda samo izravne labele kontejnera', () => {
		const c = `services:
  web:
    image: x
    deploy:
      labels:
        spaas.backup: files
    command: |
      spaas.backup: files
    labels:
      spaas.backup: files
  db:
    labels:
    - spaas.backup=postgres
`;
		expect(setBackupLabel(c, 'web', 'none')).toBe(c.replace('    labels:\n      spaas.backup: files', '    labels:\n      spaas.backup: none'));
		expect(setBackupLabel(c, 'db', 'none')).toBe(c.replace('spaas.backup=postgres', 'spaas.backup=none'));
		// bez izravnih labela: deploy.labels se ne dira
		const onlyDeploy = 'services:\n  web:\n    deploy:\n      labels:\n        spaas.backup: files\n';
		expect(setBackupLabel(onlyDeploy, 'web', 'none')).toBeNull();
	});

	it('treeText crta stablo snimke', () => {
		expect(treeText('/backups/demo/<ts>', ['manifest.json', 'config/app.yml', 'data/web/'])).toBe(
			'/backups/demo/<ts>/\n├── manifest.json\n├── config/\n│   └── app.yml\n└── data/\n    └── web/'
		);
	});
});
