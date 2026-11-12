import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { settingsTabs, type Me } from '#lib/access.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: SecretsPage } = await import('./secrets/+page.svelte');

const CLUSTER = 'age1q8x3aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaav7lt';
const PAPIR = 'age1m9wqbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb3ffa';

const OVERVIEW = {
	files: [
		{
			path: 'secrets/ldap.age',
			kind: 'ldap',
			usedWhere: 'controller',
			stanzas: 2,
			expected: 2,
			decryptable: true
		},
		{
			path: 'services/n8n/.env.age',
			kind: 'env',
			usedWhere: 'service-node',
			stanzas: 1,
			expected: 2,
			decryptable: true
		},
		{
			path: 'secrets/novo.age',
			kind: 'nesto-novo',
			usedWhere: 'nesto-novo',
			stanzas: 2,
			expected: 2,
			decryptable: false
		}
	],
	recipients: [
		{ label: 'cluster', recipient: CLUSTER, kind: 'CLUSTER' },
		{ label: 'papir u sefu', recipient: PAPIR, kind: 'RECOVERY' }
	],
	cluster: 'prod',
	recipientsState: 'UNKNOWN'
};

const NEW_KEY = 'age1zzzzcccccccccccccccccccccccccccccccccccccccccccccccccccccccc';
const COMMIT = 'abcdef1234567890abcdef1234567890abcdef12';

/** Odgovori po metodi i putanji; bilježi pozive s tijelom. */
function routes(map: Record<string, (body: unknown) => { status?: number; body: unknown }>) {
	const calls: { call: string; body: unknown }[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const call = `${init?.method ?? 'GET'} ${url}`;
			const body = init?.body ? JSON.parse(String(init.body)) : undefined;
			calls.push({ call, body });
			const key = Object.keys(map).find((k) => call.startsWith(k));
			if (!key) return new Response('{}', { status: 404 });
			const r = map[key](body);
			return new Response(JSON.stringify(r.body), { status: r.status ?? 200 });
		})
	);
	return calls;
}

function stub(body: unknown, status = 200) {
	const calls: string[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			calls.push(`${init?.method ?? 'GET'} ${url}`);
			return new Response(JSON.stringify(body), { status });
		})
	);
	return calls;
}

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('Postavke → Tajne', () => {
	it('fixed rows, inventory rows with usage, drift colour on stanza mismatch', async () => {
		const calls = stub(OVERVIEW);
		render(SecretsPage);
		await screen.findByText('services/n8n/.env.age');
		expect(calls).toEqual(['GET /api/secrets']);

		// stalni retci (nisu u gitu)
		expect(screen.getByText(t('tajne.stalno.kljucKlastera.naziv'))).toBeInTheDocument();
		expect(screen.getByText(t('tajne.stalno.wireguard.naziv'))).toBeInTheDocument();
		expect(screen.getByText(t('tajne.stalno.spaasControl.naziv'))).toBeInTheDocument();
		expect(screen.getByText(t('tajne.stalno.hostKljucevi.naziv'))).toBeInTheDocument();

		const rows = screen.getAllByTestId('secret-row');
		expect(rows).toHaveLength(3);
		const [ldap, env, novo] = rows;
		expect(within(ldap).getByText(t('tajne.vrsta.ldap'))).toBeInTheDocument();
		expect(within(ldap).getByText(t('tajne.koristi.controller'))).toBeInTheDocument();
		expect(ldap).not.toHaveClass('drift');

		expect(within(env).getByText(t('tajne.koristi.service-node'))).toBeInTheDocument();
		expect(within(env).getByText(t('tajne.primatelja', { n: 1, od: 2 }), { exact: false })).toBeInTheDocument();
		expect(within(env).getByText(t('tajne.ponovnoSifrirati'))).toBeInTheDocument();
		expect(env).toHaveClass('drift');

		// nepoznata vrsta pada na „ostalo“; ključ klastera je ne dešifrira
		expect(within(novo).getByText(t('tajne.vrsta.other'))).toBeInTheDocument();
		expect(within(novo).getByText(t('tajne.koristi.unknown'))).toBeInTheDocument();
		expect(within(novo).getByText(t('tajne.neDesifrira'))).toBeInTheDocument();
		expect(novo).toHaveClass('drift');
		expect(screen.getByText(t('tajne.zastarjelo', { n: 2 }))).toBeInTheDocument();
	});

	it('recipients box with labels and shortened keys; recovery buttons not yet offered', async () => {
		stub(OVERVIEW);
		render(SecretsPage);
		const box = await screen.findByTestId('recipients');
		expect(within(box).getByText(t('tajne.klaster'))).toBeInTheDocument();
		expect(within(box).getByText(t('tajne.recovery', { oznaka: 'papir u sefu' }))).toBeInTheDocument();
		expect(within(box).getByText('age1q8x3…v7lt')).toBeInTheDocument();
		expect(within(box).getByTitle(PAPIR)).toBeInTheDocument();
		expect(screen.getByText(t('tajne.oporavakNaslov'))).toBeInTheDocument();
		expect(screen.getByText(t('tajne.povijestNapomena'))).toBeInTheDocument();
		// ukloni samo uz recovery ključ, ne uz ključ klastera
		const rows = within(box).getAllByTestId('recipient-row');
		expect(within(rows[0]).queryByRole('button')).toBeNull();
		expect(within(rows[1]).getByRole('button', { name: t('tajne.ukloni') })).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('tajne.dodajRecovery') })).toBeEnabled();
		expect(screen.getByRole('button', { name: t('tajne.rotiraj') })).toBeEnabled();
	});

	it('shows the error from the controller', async () => {
		stub({ error: 'Nemaš pravo: postavke klastera', code: 'FORBIDDEN', perm: 'cluster.settings' }, 403);
		render(SecretsPage);
		await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('Nemaš pravo'));
		expect(screen.queryAllByTestId('secret-row')).toHaveLength(0);
	});

	it('add recovery key: modal with warning, one call, commit link after success', async () => {
		const calls = routes({
			'GET /api/secrets': () => ({ body: OVERVIEW }),
			'POST /api/secrets/recipients': () => ({
				body: { commit: COMMIT, nodesJobId: 'j9', skipped: ['docs/tude.age'] }
			})
		});
		render(SecretsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('tajne.dodajRecovery') }));
		const dialog = screen.getByRole('dialog');
		expect(within(dialog).getByText(t('tajne.dodajUpozorenje'))).toBeInTheDocument();

		// prazno polje se ne šalje
		await fireEvent.click(within(dialog).getByRole('button', { name: t('tajne.dodaj') }));
		expect(within(dialog).getByRole('alert')).toHaveTextContent(t('tajne.obavezno'));

		await fireEvent.input(within(dialog).getByLabelText(t('tajne.oznaka')), { target: { value: ' sef ' } });
		await fireEvent.input(within(dialog).getByLabelText(t('tajne.primatelj')), { target: { value: NEW_KEY } });
		await fireEvent.click(within(dialog).getByRole('button', { name: t('tajne.dodaj') }));

		const done = await screen.findByTestId('reencrypted');
		expect(done).toHaveTextContent(t('tajne.dodano'));
		expect(within(done).getByRole('link')).toHaveAttribute('href', `/history?commit=${COMMIT}`);
		expect(calls.filter((c) => c.call.startsWith('POST'))).toEqual([
			{ call: 'POST /api/secrets/recipients', body: { label: 'sef', recipient: NEW_KEY } }
		]);
		expect(screen.queryByRole('dialog')).toBeNull();
		// datoteke koje nisu tajne klastera i kontroler ih ne čita: ostale su kakve jesu
		expect(screen.getByTestId('reencrypt-skipped')).toHaveTextContent('docs/tude.age');
	});

	it('plugin recipient error from the controller stays in the modal', async () => {
		routes({
			'GET /api/secrets': () => ({ body: OVERVIEW }),
			'POST /api/secrets/recipients': () => ({
				status: 422,
				body: { violations: [{ code: 'PLUGIN_RECIPIENT_UNSUPPORTED', message: 'potreban je age-plugin' }] }
			})
		});
		render(SecretsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('tajne.dodajRecovery') }));
		const dialog = screen.getByRole('dialog');
		await fireEvent.input(within(dialog).getByLabelText(t('tajne.oznaka')), { target: { value: 'yubi' } });
		await fireEvent.input(within(dialog).getByLabelText(t('tajne.primatelj')), {
			target: { value: 'age1yubikey1qqq' }
		});
		await fireEvent.click(within(dialog).getByRole('button', { name: t('tajne.dodaj') }));
		await waitFor(() => expect(within(dialog).getByRole('alert')).toHaveTextContent('age-plugin'));
	});

	it('remove recovery key asks for confirmation and warns about the last one', async () => {
		const calls = routes({
			'GET /api/secrets': () => ({ body: OVERVIEW }),
			'DELETE /api/secrets/recipients/': () => ({ body: { commit: COMMIT, nodesJobId: null } })
		});
		render(SecretsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('tajne.ukloni') }));
		const confirm = screen.getByRole('alertdialog');
		expect(confirm).toHaveTextContent(t('tajne.ukloniZadnji'));
		await fireEvent.click(within(confirm).getByRole('button', { name: t('tajne.ukloniDa') }));
		await screen.findByTestId('reencrypted');
		expect(calls.map((c) => c.call)).toContain(`DELETE /api/secrets/recipients/${PAPIR}`);
	});

	it('rotation needs the cluster name, then shows job steps', async () => {
		const calls = routes({
			'GET /api/secrets': () => ({ body: OVERVIEW }),
			'POST /api/secrets/rotate': () => ({ body: { jobId: 'r1' } }),
			'GET /api/jobs/r1': () => ({
				body: {
					id: 'r1',
					title: 'Rotacija ključa klastera',
					status: 'ok',
					steps: [
						{ name: 'novi ključ', status: 'ok', detail: '' },
						{ name: 'ponovno šifriranje', status: 'ok', detail: COMMIT },
						{ name: 'zamjena ključa', status: 'ok', detail: '' }
					],
					log: '',
					startedAt: null,
					finishedAt: null,
					code: null
				}
			})
		});
		render(SecretsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('tajne.rotiraj') }));
		const confirm = screen.getByRole('alertdialog');
		expect(confirm).toHaveTextContent(t('tajne.povijestNapomena'));
		const go = within(confirm).getByRole('button', { name: t('tajne.rotirajDa') });
		expect(go).toBeDisabled();
		await fireEvent.input(within(confirm).getByRole('textbox'), { target: { value: 'prod' } });
		expect(go).toBeEnabled();
		await fireEvent.click(go);

		const job = await screen.findByTestId('rotation-job');
		await waitFor(() => expect(within(job).getByText('zamjena ključa')).toBeInTheDocument());
		expect(within(job).getByText(t('tajne.posaoGotov'))).toBeInTheDocument();
		expect(calls.find((c) => c.call === 'POST /api/secrets/rotate')?.body).toEqual({ confirm: 'prod' });
	});

	it('runningRotationFollowedAfterNavigation: posao koji već traje prati se, gumbi onemogućeni', async () => {
		routes({
			'GET /api/secrets': () => ({ body: { ...OVERVIEW, rotationJob: 'r7' } }),
			'GET /api/jobs/r7': () => ({
				body: {
					id: 'r7',
					title: 'Rotacija ključa klastera',
					status: 'running',
					steps: [{ name: 'ponovno šifriranje', status: 'running', detail: '' }],
					log: '',
					startedAt: null,
					finishedAt: null,
					code: null
				}
			})
		});
		render(SecretsPage);
		const job = await screen.findByTestId('rotation-job');
		await waitFor(() => expect(within(job).getByText('ponovno šifriranje')).toBeInTheDocument());
		expect(screen.getByRole('button', { name: t('tajne.rotiraj') })).toBeDisabled();
		expect(screen.getByRole('button', { name: t('tajne.dodajRecovery') })).toBeDisabled();
	});

	it('addRecoveryModalFocusAndEscape: fokus na oznaku, Escape zatvara bez poziva', async () => {
		const calls = routes({ 'GET /api/secrets': () => ({ body: OVERVIEW }) });
		render(SecretsPage);
		await fireEvent.click(await screen.findByRole('button', { name: t('tajne.dodajRecovery') }));
		const dialog = screen.getByRole('dialog');
		await waitFor(() => expect(document.activeElement).toBe(within(dialog).getByLabelText(t('tajne.oznaka'))));
		await fireEvent.keyDown(window, { key: 'Escape' });
		expect(screen.queryByRole('dialog')).toBeNull();
		expect(calls.some((c) => c.call.startsWith('POST'))).toBe(false);
	});

	it('recipients state: says current only when the marker matches', async () => {
		routes({ 'GET /api/secrets': () => ({ body: { ...OVERVIEW, recipientsState: 'STALE' } }) });
		render(SecretsPage);
		expect(await screen.findByTestId('recipients-state')).toHaveTextContent(t('tajne.stanjePrimatelja.STALE'));
		expect(screen.queryByText(t('tajne.stanjePrimatelja.CURRENT'))).toBeNull();
	});

	it('tab only with cluster.settings', () => {
		const me = (cluster: string[]): Me => ({
			username: 'ana',
			displayName: null,
			source: 'local',
			mfa: true,
			viewAs: null,
			cluster,
			services: {},
			anyService: [],
			rbacInvalid: null
		});
		expect(settingsTabs(me(['cluster.settings'])).map((x) => x.href)).toContain('/settings/secrets');
		expect(settingsTabs(me(['users.manage'])).map((x) => x.href)).not.toContain('/settings/secrets');
	});
});
