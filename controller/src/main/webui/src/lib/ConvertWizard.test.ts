import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: ConvertWizard } = await import('./ConvertWizard.svelte');

afterEach(() => vi.unstubAllGlobals());

describe('ConvertWizard', () => {
	it('polja su zaključana dok se plan računa', async () => {
		let resolve: (r: Response) => void = () => {};
		vi.stubGlobal(
			'fetch',
			vi.fn(() => new Promise<Response>((r) => (resolve = r)))
		);
		render(ConvertWizard, { service: 'demo', baseDomain: 'dev.local', sources: {}, oncancel: () => {} });
		const sub = screen.getByLabelText(new RegExp(t('preuzet.poddomena'))) as HTMLInputElement;
		await fireEvent.click(screen.getByRole('button', { name: t('preuzet.plan') }));
		expect(sub).toBeDisabled();
		expect(screen.getByLabelText(t('preuzet.port'))).toBeDisabled();

		resolve(
			new Response(
				JSON.stringify({
					service: 'demo',
					compose: 'services: {}\n',
					volumeMoves: [],
					originalPorts: [],
					domain: null,
					notes: []
				}),
				{ status: 200 }
			)
		);
		await waitFor(() => expect(sub).not.toBeDisabled());
		expect(screen.getByRole('button', { name: t('preuzet.pokreniUskladivanje') })).toBeInTheDocument();
	});

	it('objašnjava domene izvan osnovne domene i usklađivanje na mjestu', async () => {
		vi.stubGlobal(
			'fetch',
			vi.fn(async () =>
				new Response(
					JSON.stringify({
						service: 'demo',
						compose: 'services: {}\n',
						volumeMoves: [],
						originalPorts: [],
						domain: null,
						notes: [],
						inPlace: true
					}),
					{ status: 200 }
				)
			)
		);
		render(ConvertWizard, { service: 'demo', baseDomain: 'dev.local', sources: {}, oncancel: () => {} });
		expect(screen.getByText(t('preuzet.izvanBaze', { baza: 'dev.local' }))).toBeInTheDocument();
		expect(screen.queryByText(t('preuzet.naMjestu'))).not.toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('preuzet.plan') }));

		await waitFor(() => expect(screen.getByText(t('preuzet.naMjestu'))).toBeInTheDocument());
	});
});
