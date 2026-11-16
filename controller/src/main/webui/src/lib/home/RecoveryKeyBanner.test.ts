import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';
import RecoveryKeyBanner from './RecoveryKeyBanner.svelte';

let recoveryKeys = 0;
let fetched = 0;

function me(cluster: string[]) {
	session.me = {
		username: 'ana',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster,
		services: {},
		anyService: [],
		rbacInvalid: null
	};
}

beforeEach(() => {
	fetched = 0;
	vi.stubGlobal(
		'fetch',
		vi.fn(async () => {
			fetched++;
			return new Response(
				JSON.stringify({ available: true, unavailableCode: null, running: false, recoveryKeys })
			);
		})
	);
});

afterEach(() => {
	vi.unstubAllGlobals();
	session.me = null;
});

describe('banner bez recovery ključa', () => {
	it('crveni banner za cluster.settings kad klaster nema recovery ključ', async () => {
		recoveryKeys = 0;
		me(['cluster.settings', 'node.view']);
		render(RecoveryKeyBanner);
		const b = await screen.findByTestId('bez-recovery-kljuca');
		expect(b.classList.contains('bad')).toBe(true);
		expect(b.textContent).toContain(t('pregled.bezRecovery'));
		expect(b.querySelector('a')?.getAttribute('href')).toBe('/settings/secrets');
	});

	it('nema bannera s recovery ključem', async () => {
		recoveryKeys = 2;
		me(['cluster.settings']);
		render(RecoveryKeyBanner);
		await vi.waitFor(() => expect(fetched).toBe(1));
		expect(screen.queryByTestId('bez-recovery-kljuca')).toBeNull();
	});

	it('bez cluster.settings ne pita poslužitelj', async () => {
		recoveryKeys = 0;
		me(['node.view']);
		render(RecoveryKeyBanner);
		await new Promise((r) => setTimeout(r, 20));
		expect(fetched).toBe(0);
		expect(screen.queryByTestId('bez-recovery-kljuca')).toBeNull();
	});
});
