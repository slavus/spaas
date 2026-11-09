import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string; body: unknown };

function stubApi(calls: Call[]) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : null });
			let body: unknown = {};
			if (url === '/api/status') {
				body = { head: 'h1', repoError: null, driftError: null, cluster: 'c', baseDomain: 'test.local', nodes: ['edge'] };
			} else if (url === '/api/import') {
				body = { compose: 'services: {}\n', env: [], exposedContainer: null, exposedPort: null, notes: [] };
			} else if (method === 'PUT') {
				body = { commit: 'abc1234', applied: true, applyError: null };
			}
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

afterEach(() => vi.unstubAllGlobals());

describe('novi servis', () => {
	it('čarobnjak šalje create=true da ne pregazi postojeći servis', async () => {
		const calls: Call[] = [];
		stubApi(calls);
		render(Page);

		await fireEvent.input(screen.getByLabelText(new RegExp(t('novi.ime'))), { target: { value: 'demo' } });
		await fireEvent.input(screen.getByLabelText(t('novi.compose')), { target: { value: 'services: {}' } });
		await fireEvent.click(screen.getByText(t('novi.pregledaj')));
		await waitFor(() => expect(screen.getByText(t('novi.dalje')).closest('button')).not.toBeDisabled());
		await fireEvent.click(screen.getByText(t('novi.dalje')));
		await fireEvent.click(screen.getByText(t('novi.dalje')));
		await waitFor(() => expect(screen.getByText(t('novi.stvori'))).toBeTruthy());
		await fireEvent.click(screen.getByText(t('novi.stvori')));

		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(put.url).toBe('/api/services/demo');
		expect(put.body).toMatchObject({ create: true, spec: { name: 'demo', node: 'edge' } });
		// pregled se ponavlja za izabrani node: prikazani compose je onaj koji se commita
		const imports = calls.filter((c) => c.url === '/api/import');
		expect(imports).toHaveLength(2);
		expect(imports[1].body).toMatchObject({ name: 'demo', node: 'edge', domain: null });
	});
});
