import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/svelte';
import { session } from '#lib/session.svelte.ts';

const state = vi.hoisted(() => ({ tab: 'security' }));
vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({
	page: {
		get url() {
			return new URL(`http://localhost/nodes/n1?tab=${state.tab}`);
		},
		params: { name: 'n1' }
	}
}));

const { default: Page } = await import('./[name]/+page.svelte');

const NODE = { name: 'n1', address: '10.0.0.1', origin: 'spaas', mode: 'ssh', labels: [], edge: false };

function stub() {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string) => {
			const body =
				url === '/api/nodes' ? [NODE] : url === '/api/services' || url.startsWith('/api/attention') ? [] : {};
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

afterEach(() => {
	vi.unstubAllGlobals();
	state.tab = 'security';
});

describe('kartice noda prema pravima', () => {
	it('nodeTabsReadOnlyWithoutNodeManage: sustav, sigurnost i profil bez node.manage i u „prikaži kao“', async () => {
		stub();
		for (const tab of ['system', 'security', 'profile']) {
			state.tab = tab;
			session.me = { ...session.me!, cluster: ['node.view'], viewAs: null };
			const viewer = render(Page);
			expect(await screen.findByTestId('node-tab-ro')).toBeDisabled();
			viewer.unmount();

			session.me = { ...session.me!, cluster: ['node.view', 'node.manage'], viewAs: 'ana' };
			const viewAs = render(Page);
			expect(await screen.findByTestId('node-tab-ro')).toBeDisabled();
			viewAs.unmount();

			session.me = { ...session.me!, cluster: ['node.view', 'node.manage'], viewAs: null };
			const manager = render(Page);
			expect(await screen.findByTestId('node-tab-ro')).not.toBeDisabled();
			manager.unmount();
		}
	});
});
