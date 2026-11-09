import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));

const { default: ServiceDelete } = await import('./ServiceDelete.svelte');
const { default: ServiceRelease } = await import('./ServiceRelease.svelte');

type Call = { method: string; url: string; body: unknown };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function stub(route: (method: string, url: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			return route(method, url) ?? json({});
		})
	);
	return calls;
}

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

describe('ServiceDelete', () => {
	it('briše tek nakon upisa točnog imena i vodi na stranicu posla', async () => {
		const calls = stub((method) => (method === 'DELETE' ? json({ jobId: 'j1' }) : undefined));
		render(ServiceDelete, { service: 'app', node: 'n1' });

		expect(screen.getByText(t('servisBrisanje.opis'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('servisBrisanje.obrisi') }));
		const confirm = screen.getByRole('button', { name: t('servisBrisanje.potvrdi') }) as HTMLButtonElement;
		const input = screen.getByLabelText(t('servisBrisanje.potvrdaPolje'));
		expect(confirm.disabled).toBe(true);
		await fireEvent.input(input, { target: { value: 'App' } });
		expect(confirm.disabled).toBe(true);
		await fireEvent.input(input, { target: { value: 'app ' } });
		expect(confirm.disabled).toBe(true);
		await fireEvent.input(input, { target: { value: 'app' } });
		expect(confirm.disabled).toBe(false);
		await fireEvent.click(confirm);

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/j1'));
		const del = calls.find((c) => c.method === 'DELETE');
		expect(del?.url).toBe('/api/services/app');
		expect(del?.body).toEqual({ confirmName: 'app' });
	});

	it('bez offsite cilja kaže da je završni backup samo na nodeu', async () => {
		stub((method, url) => (url === '/api/backup/target' ? new Response(null, { status: 204 }) : undefined));
		render(ServiceDelete, { service: 'app', node: 'n1' });
		await fireEvent.click(screen.getByRole('button', { name: t('servisBrisanje.obrisi') }));

		expect(await screen.findByText(t('servisBrisanje.samoNaNodeu', { node: 'n1' }))).toBeInTheDocument();
	});

	it('s offsite ciljem nema upozorenja', async () => {
		const calls = stub((method, url) =>
			url === '/api/backup/target' ? json({ url: 's3:https://s3.example/b' }) : undefined
		);
		render(ServiceDelete, { service: 'app', node: 'n1' });
		await fireEvent.click(screen.getByRole('button', { name: t('servisBrisanje.obrisi') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/backup/target')).toBe(true));

		expect(screen.queryByText(t('servisBrisanje.samoNaNodeu', { node: 'n1' }))).toBeNull();
	});

	it('greška (npr. zauzet node) ostaje u dijalogu', async () => {
		stub((method) =>
			method === 'DELETE' ? json({ error: 'Na nodeu n1 radi: vraćanje backupa', code: 'NODE_BUSY' }, 409) : undefined
		);
		render(ServiceDelete, { service: 'app', node: 'n1' });
		await fireEvent.click(screen.getByRole('button', { name: t('servisBrisanje.obrisi') }));
		await fireEvent.input(screen.getByLabelText(t('servisBrisanje.potvrdaPolje')), { target: { value: 'app' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisBrisanje.potvrdi') }));

		expect(await screen.findByRole('alert')).toHaveTextContent('vraćanje backupa');
		expect(goto).not.toHaveBeenCalled();
	});
});

describe('ServiceRelease', () => {
	it('otpušta nakon potvrde i vraća na popis servisa', async () => {
		const calls = stub((method) => (method === 'POST' ? json({ commit: 'abc1234def' }) : undefined));
		render(ServiceRelease, { service: 'stari', project: 'stari-projekt' });

		await fireEvent.click(screen.getByRole('button', { name: t('servisOtpustanje.otpusti') }));
		expect(screen.getByRole('alertdialog')).toHaveTextContent('stari-projekt');
		expect(calls.filter((c) => c.method === 'POST')).toHaveLength(0);
		await fireEvent.click(screen.getByRole('button', { name: t('servisOtpustanje.potvrdi') }));

		await waitFor(() => expect(goto).toHaveBeenCalledWith('/services'));
		expect(calls.find((c) => c.method === 'POST')?.url).toBe('/api/services/stari/release');
	});
});
