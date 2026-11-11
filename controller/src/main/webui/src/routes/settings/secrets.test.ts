import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/svelte';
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
	]
};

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
		// dodavanje recovery ključa i rotacija dolaze s ponovnim šifriranjem
		expect(screen.queryByRole('button')).toBeNull();
	});

	it('shows the error from the controller', async () => {
		stub({ error: 'Nemaš pravo: postavke klastera', code: 'FORBIDDEN', perm: 'cluster.settings' }, 403);
		render(SecretsPage);
		await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('Nemaš pravo'));
		expect(screen.queryAllByTestId('secret-row')).toHaveLength(0);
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
