import { afterEach, describe, expect, it, vi } from 'vitest';
import { createRawSnippet } from 'svelte';
import { render, screen } from '@testing-library/svelte';
import type { Me } from '#lib/access.ts';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

const state = vi.hoisted(() => ({ url: new URL('http://localhost/settings/users') }));
vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({
	page: {
		get url() {
			return state.url;
		}
	}
}));

const { default: Layout } = await import('./+layout.svelte');

const children = createRawSnippet(() => ({
	render: () => '<div><button type="button">Spremi</button><input aria-label="polje" /></div>'
}));
const props = { children, data: {}, params: {} } as never;

function me(over: Partial<Me> = {}): Me {
	return {
		username: 'hrvoje',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster: ['users.manage', 'audit.view', 'cluster.settings'],
		services: {},
		anyService: [],
		rbacInvalid: null,
		...over
	};
}

afterEach(() => {
	state.url = new URL('http://localhost/settings/users');
});

describe('Postavke u načinu „prikaži kao“', () => {
	it('viewAsSettingsReadOnly: kartica je u onemogućenom fieldsetu s napomenom; audit ostaje upotrebljiv', () => {
		session.me = me({ viewAs: 'ana' });
		const first = render(Layout, props);
		expect(screen.getByText(t('postavke.samoCitanjePrikaziKao'))).toBeInTheDocument();
		expect(screen.getByTestId('settings-readonly')).toBeDisabled();
		expect(screen.getByRole('button', { name: 'Spremi' })).toBeDisabled();
		expect(screen.getByLabelText('polje')).toBeDisabled();
		first.unmount();

		// audit log ima samo filtere (čitanje)
		state.url = new URL('http://localhost/settings/audit');
		const second = render(Layout, props);
		expect(screen.queryByTestId('settings-readonly')).toBeNull();
		expect(screen.getByRole('button', { name: 'Spremi' })).not.toBeDisabled();
		second.unmount();

		// izvan načina „prikaži kao“ ništa nije onemogućeno
		state.url = new URL('http://localhost/settings/users');
		session.me = me();
		render(Layout, props);
		expect(screen.queryByText(t('postavke.samoCitanjePrikaziKao'))).toBeNull();
		expect(screen.getByRole('button', { name: 'Spremi' })).not.toBeDisabled();
	});
});
