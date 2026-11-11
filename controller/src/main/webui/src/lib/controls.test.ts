import { afterEach, describe, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

const { default: ServiceControls } = await import('./ServiceControls.svelte');

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

afterEach(() => vi.unstubAllGlobals());

describe('ServiceControls', () => {
	it('zauzet servis (posao ili čuvar): start, stop i restart nisu dostupni, razlog je naveden', async () => {
		vi.stubGlobal(
			'fetch',
			vi.fn(async () => json([{ name: 'web', state: 'running', health: '' }]))
		);
		render(ServiceControls, { service: 'app', busyReason: 'premještanje: stanje commita nepoznato' });

		expect(
			screen.getByText(t('akcije.zauzet', { razlog: 'premještanje: stanje commita nepoznato' }))
		).toBeInTheDocument();
		await waitFor(() => expect(screen.getByText(t('akcije.radi', { n: 1 }))).toBeInTheDocument());
		for (const label of ['akcije.start', 'akcije.restart', 'akcije.stop']) {
			expect((screen.getByRole('button', { name: t(label) }) as HTMLButtonElement).disabled).toBe(true);
		}
	});

	it('bez zauzeća restart i stop rade', async () => {
		vi.stubGlobal(
			'fetch',
			vi.fn(async () => json([{ name: 'web', state: 'running', health: '' }]))
		);
		render(ServiceControls, { service: 'app' });
		await waitFor(() =>
			expect((screen.getByRole('button', { name: t('akcije.restart') }) as HTMLButtonElement).disabled).toBe(false)
		);
		expect(screen.queryByText(/zauzet/)).toBeNull();
	});
});
