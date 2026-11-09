import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: Page } = await import('./+page.svelte');

type Call = { method: string; url: string; body: unknown };

const EDGE_ONLY = [{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [], memAvailableMb: 3000 }];

function stubApi(calls: Call[], nodes: unknown[] = EDGE_ONLY, allowServicesOnEdge = true) {
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : null });
			let body: unknown = {};
			if (url === '/api/status') {
				body = {
					head: 'h1',
					repoError: null,
					driftError: null,
					cluster: 'c',
					baseDomain: 'test.local',
					nodes: (nodes as { name: string }[]).map((n) => n.name),
					edgeNode: 'edge',
					allowServicesOnEdge
				};
			} else if (url === '/api/nodes') {
				body = nodes;
			} else if (url === '/api/import') {
				body = { compose: 'services: {}\n', env: [], exposedContainer: null, exposedPort: null, notes: [] };
			} else if (method === 'PUT') {
				body = { commit: 'abc1234', applied: true, applyError: null };
			}
			return new Response(JSON.stringify(body), { status: 200 });
		})
	);
}

afterEach(() => {
	vi.unstubAllGlobals();
	// stanje sesije je zajedničko modulu: svaki test učitava svoje
	session.status = null;
});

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

	it('smještaj: preporuka je node s najviše slobodnog RAM-a, edge nije ponuđen', async () => {
		const calls: Call[] = [];
		stubApi(calls, [
			{ name: 'edge', address: '10.0.0.1', edge: true, basePath: null, services: [], memAvailableMb: 30000 },
			{ name: 'n1', address: '10.0.0.2', edge: false, basePath: null, services: [], memAvailableMb: 4096 },
			{ name: 'n2', address: '10.0.0.3', edge: false, basePath: null, services: [], memAvailableMb: 12288 }
		], false);
		render(Page);

		await fireEvent.input(screen.getByLabelText(new RegExp(t('novi.ime'))), { target: { value: 'demo' } });
		await fireEvent.input(screen.getByLabelText(t('novi.compose')), { target: { value: 'services: {}' } });
		await fireEvent.click(screen.getByText(t('novi.pregledaj')));
		await waitFor(() => expect(screen.getByText(t('novi.dalje')).closest('button')).not.toBeDisabled());
		await fireEvent.click(screen.getByText(t('novi.dalje')));

		const select = screen.getByLabelText(t('novi.node')) as HTMLSelectElement;
		expect(select.value).toBe('n2');
		expect([...select.options].map((o) => o.value)).toEqual(['n2', 'n1']);
		expect(select.options[0].textContent).toContain(t('smjestaj.preporuka'));
		expect(screen.getByText(t('smjestaj.edgeIskljucen', { edge: 'edge' }))).toBeInTheDocument();
	});
});
