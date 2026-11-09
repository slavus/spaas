import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { ContainerInfo, NodeSummary, ServiceDetail } from '#lib/api.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: ServiceSettings } = await import('./ServiceSettings.svelte');
const { initialSettings, limitBounds, rebaseSettings, settingsChanged, settingsRequest } = await import(
	'./settings'
);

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

afterEach(() => vi.unstubAllGlobals());

const node = (hw: NodeSummary['hw'], memTotalMb: number | null = null): NodeSummary => ({
	name: 'n1',
	address: '10.0.0.1',
	edge: false,
	basePath: '/services',
	services: [],
	hw,
	memTotalMb
});

const containers: ContainerInfo[] = [
	{ name: 'web', image: 'nginx', backup: 'files', cpus: 1, memoryMb: 512 },
	{ name: 'db', image: 'postgres:16', backup: 'postgres', cpus: 0.5, memoryMb: 256 }
];

const detail: ServiceDetail = {
	spec: { name: 'app', node: 'n1', domain: 'app.test.local', expose: { container: 'web', port: 80 } },
	compose: '',
	env: [],
	head: 'abc1234'
};

describe('limitBounds', () => {
	it('slidersBoundedByNodeResources', () => {
		const b = limitBounds(node({ cores: 4, memMb: 8192, diskGb: 100 }), { cpus: 1, memoryMb: 512 });
		expect(b.cpus).toMatchObject({ min: 0.1, max: 4 });
		expect(b.memoryMb).toMatchObject({ min: 64, max: 8192 });
		expect(b.known).toBe(true);

		// bez hw vrijedi RAM iz /proc/meminfo
		expect(limitBounds(node(null, 2048), { cpus: 1, memoryMb: 512 }).memoryMb.max).toBe(2048);
		// trenutna vrijednost iznad noda ostaje vidljiva na klizaču
		expect(limitBounds(node({ cores: 2, memMb: 1024, diskGb: null }), { cpus: 3, memoryMb: 2048 })).toMatchObject({
			cpus: { max: 3 },
			memoryMb: { max: 2048 }
		});
		// nepoznat node: klizač ne obećava ništa iznad trenutne vrijednosti i zadanog raspona
		const unknown = limitBounds(null, { cpus: 1, memoryMb: 512 });
		expect(unknown.known).toBe(false);
		expect(unknown.cpus.max).toBeGreaterThanOrEqual(1);
	});
});

describe('settingsRequest', () => {
	it('šalje samo promijenjene limite i punu domenu', () => {
		const initial = initialSettings(detail, containers, 'test.local');
		expect(initial.subdomain).toBe('app');
		const draft = structuredClone(initial);
		expect(settingsChanged(draft, initial)).toBe(false);
		draft.subdomain = 'novi';
		draft.limits.db.cpus = 0.30000000000000004;
		expect(settingsChanged(draft, initial)).toBe(true);

		expect(settingsRequest(draft, initial, 'test.local', 'abc1234')).toEqual({
			domain: 'novi.test.local',
			expose: { container: 'web', port: 80 },
			limits: { db: { cpus: 0.3, memoryMb: 256 } },
			expectedHead: 'abc1234'
		});
		draft.subdomain = '  ';
		expect(settingsRequest(draft, initial, 'test.local', 'abc1234').domain).toBeNull();
	});
});

describe('rebaseSettings', () => {
	it('nakon 409 polja koja korisnik nije dirao uzimaju novu vrijednost iz gita', () => {
		const oldInitial = initialSettings(detail, containers, 'test.local');
		const draft = structuredClone(oldInitial);
		draft.limits.web.memoryMb = 1024; // korisnik je mijenjao samo memoriju weba

		// u međuvremenu je netko promijenio domenu, izloženi port i limite baze
		const fresh = initialSettings(
			{ ...detail, spec: { ...detail.spec, domain: 'drugo.test.local', expose: { container: 'web', port: 8080 } } },
			[containers[0], { ...containers[1], cpus: 2, memoryMb: 2048 }],
			'test.local'
		);

		const rebased = rebaseSettings(draft, oldInitial, fresh);

		expect(rebased.subdomain).toBe('drugo');
		expect(rebased.port).toBe(8080);
		expect(rebased.limits.db).toEqual({ cpus: 2, memoryMb: 2048 });
		expect(rebased.limits.web).toEqual({ cpus: 1, memoryMb: 1024 });
		// spremanje šalje samo korisnikovu promjenu prema novoj osnovi
		expect(settingsRequest(rebased, fresh, 'test.local', 'h2').limits).toEqual({
			web: { cpus: 1, memoryMb: 1024 }
		});
	});
});

describe('ServiceSettings', () => {
	it('sprema kroz PUT /settings i klizači prate node', async () => {
		const calls = stub((method, url) => {
			if (url === '/api/nodes') return json([node({ cores: 2, memMb: 4096, diskGb: 50 })]);
			if (method === 'PUT') return json({ commit: 'def5678', applied: true, applyError: null });
			if (url === '/api/services/app') return json({ ...detail, head: 'def5678' });
			return undefined;
		});
		const onsaved = vi.fn();
		render(ServiceSettings, { service: 'app', detail, containers, baseDomain: 'test.local', onsaved });

		const cpu = (await screen.findByLabelText(t('servisPostavke.cpuZa', { kontejner: 'web' }))) as HTMLInputElement;
		await waitFor(() => expect(cpu.max).toBe('2'));
		expect(cpu.min).toBe('0.1');
		const mem = screen.getByLabelText(t('servisPostavke.memorijaZa', { kontejner: 'web' })) as HTMLInputElement;
		expect(mem.max).toBe('4096');

		const save = screen.getByRole('button', { name: t('servisPostavke.spremi') }) as HTMLButtonElement;
		expect(save.disabled).toBe(true);
		await fireEvent.input(mem, { target: { value: '1024' } });
		expect(save.disabled).toBe(false);
		await fireEvent.click(save);

		await waitFor(() => expect(onsaved).toHaveBeenCalled());
		const put = calls.find((c) => c.method === 'PUT');
		expect(put?.url).toBe('/api/services/app/settings');
		expect(put?.body).toEqual({
			domain: 'app.test.local',
			expose: { container: 'web', port: 80 },
			limits: { web: { cpus: 1, memoryMb: 1024 } },
			expectedHead: 'abc1234'
		});
		expect(await screen.findByRole('status')).toHaveTextContent('def5678'.slice(0, 7));
	});
});
