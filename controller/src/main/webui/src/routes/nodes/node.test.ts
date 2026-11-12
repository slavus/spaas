import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

const state = vi.hoisted(() => ({ tab: 'security' }));
vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({
	page: {
		get url() {
			return new URL(`http://localhost/nodes/n1${state.tab ? `?tab=${state.tab}` : ''}`);
		},
		params: { name: 'n1' }
	}
}));

// popis nodeova mjeri visinu (bind:clientHeight); jsdom nema ResizeObserver
globalThis.ResizeObserver ??= class {
	observe() {}
	unobserve() {}
	disconnect() {}
} as unknown as typeof ResizeObserver;

const { default: Page } = await import('./[name]/+page.svelte');
const { default: ListPage } = await import('./+page.svelte');

const NODE = { name: 'n1', address: '10.0.0.1', origin: 'spaas', mode: 'ssh', labels: [], edge: false, services: [] };

function stub(node: Record<string, unknown> = NODE) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			let body: unknown = {};
			if (url === '/api/nodes') body = [node];
			else if (url === '/api/attention/nodes') body = {};
			else if (url === '/api/attention/handshakes') body = { ages: {} };
			else if (url === '/api/services' || url.startsWith('/api/attention')) body = [];
			else if (url === '/api/nodes/n1/fail2ban') body = { jails: [{ name: 'sshd', banned: ['203.0.113.9'] }] };
			else if (url === '/api/nodes/n1/os-updates') body = { status: { available: 3, packages: [], repos: [] } };
			else if (url === '/api/nodes/n1/profile') body = { profiles: [], status: null };
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

function as(cluster: string[], viewAs: string | null = null) {
	session.me = { ...session.me!, cluster, viewAs };
}

afterEach(() => {
	vi.unstubAllGlobals();
	state.tab = 'security';
});

const button = (key: string) => screen.queryByRole('button', { name: t(key) });

describe('kartice noda prema pravima', () => {
	it('operatorNodeTabs: node.manage bez cluster.settings nema profil ni odblokiranje, ali ima ažuriranje i suhu probu', async () => {
		stub();
		as(['node.view', 'node.manage']);
		state.tab = 'profile';
		const profile = render(Page);
		expect(await screen.findByRole('button', { name: t('profil.suhaProba') })).not.toBeDisabled();
		expect(button('profil.spremi')).toBeNull();
		expect(button('profil.primijeni')).toBeNull();
		expect(screen.getByTestId('profile-form')).toBeDisabled();
		profile.unmount();

		state.tab = 'security';
		const security = render(Page);
		expect(await screen.findByText('203.0.113.9')).toBeInTheDocument();
		expect(button('sigurnost.odbanaj')).toBeNull();
		// osvježavanje je samo čitanje: dostupno svima
		expect(button('sigurnost.osvjezi')).not.toBeDisabled();
		security.unmount();

		state.tab = 'system';
		render(Page);
		expect(await screen.findByRole('button', { name: t('sustav.provjeri') })).not.toBeDisabled();
	});

	it('nodeTabsForViewerAndViewAs: čitač bez akcija; admin u „prikaži kao“ s onemogućenim akcijama', async () => {
		stub();
		as(['node.view']);
		state.tab = 'system';
		const viewer = render(Page);
		await waitFor(() => expect(screen.queryByText(t('node.ucitavam'))).toBeNull());
		expect(button('sustav.provjeri')).toBeNull();
		expect(button('sustav.azuriraj')).toBeNull();
		viewer.unmount();

		as(['node.view', 'node.manage', 'cluster.settings'], 'ana');
		state.tab = 'security';
		const viewAs = render(Page);
		expect(await screen.findByRole('button', { name: t('sigurnost.odbanaj') })).toBeDisabled();
		viewAs.unmount();

		as(['node.view', 'node.manage', 'cluster.settings']);
		render(Page);
		expect(await screen.findByRole('button', { name: t('sigurnost.odbanaj') })).not.toBeDisabled();
	});

	it('osUpdateAndResumeNeedNodeManage: „Ažuriraj OS“ i „nastavi pripremu“ samo uz node.manage, u „prikaži kao“ onemogućeni', async () => {
		stub({ ...NODE, provisioning: 'failed', provisioningStep: 'docker' });
		as(['node.view']);
		const list = render(ListPage);
		await screen.findByText(t('nodeovi.jedNodeova'), { exact: false });
		expect(button('nodeovi.azurirajOs')).toBeNull();
		list.unmount();

		state.tab = '';
		const overview = render(Page);
		await screen.findByText(t('nodeovi.priprema.failed'));
		expect(button('node.nastaviPripremu')).toBeNull();
		overview.unmount();

		as(['node.view', 'node.manage'], 'ana');
		const list2 = render(ListPage);
		expect(await screen.findByRole('button', { name: t('nodeovi.azurirajOs') })).toBeDisabled();
		list2.unmount();
		render(Page);
		expect(await screen.findByRole('button', { name: t('node.nastaviPripremu') })).toBeDisabled();
	});
});
