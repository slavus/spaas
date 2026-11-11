import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';
import type { ContainerInfo, NodeSummary, ServiceDetail } from '#lib/api.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: ServiceSettings } = await import('./ServiceSettings.svelte');
const { default: DnsWarning } = await import('./DnsWarning.svelte');
const {
	domainError,
	draftDomain,
	initialSettings,
	l4PortsChanged,
	l4RowError,
	limitBounds,
	rebaseSettings,
	settingsChanged,
	settingsRequest,
	wizardDomain
} = await import('./settings');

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
	it('šalje samo promijenjene limite i domenu samo kad se mijenja', () => {
		const initial = initialSettings(detail, containers, 'test.local');
		expect(initial).toMatchObject({ custom: false, domainInput: 'app' });
		const draft = structuredClone(initial);
		expect(settingsChanged(draft, initial)).toBe(false);
		expect('domain' in settingsRequest(draft, initial, 'test.local', 'abc1234')).toBe(false);
		draft.domainInput = 'novi';
		draft.limits.db.cpus = 0.30000000000000004;
		expect(settingsChanged(draft, initial)).toBe(true);

		expect(settingsRequest(draft, initial, 'test.local', 'abc1234')).toEqual({
			domain: 'novi.test.local',
			expose: { container: 'web', port: 80 },
			limits: { db: { cpus: 0.3, memoryMb: 256 } },
			expectedHead: 'abc1234'
		});
		// prazno uklanja domenu
		draft.domainInput = '  ';
		expect(settingsRequest(draft, initial, 'test.local', 'abc1234').domain).toBe('');
	});

	it('interni servis ne dobiva izloženi kontejner iz zadanih vrijednosti obrasca', () => {
		const internal: ServiceDetail = { ...detail, spec: { name: 'db', node: 'n1', domain: null, expose: null } };
		const initial = initialSettings(internal, containers, 'test.local');
		const limitsOnly = structuredClone(initial);
		limitsOnly.limits.web.memoryMb = 1024;
		expect(settingsRequest(limitsOnly, initial, 'test.local', 'h').expose).toBeNull();

		// izričita promjena kontejnera ili porta šalje izloženi kontejner
		expect(settingsRequest({ ...structuredClone(initial), port: 8080 }, initial, 'test.local', 'h').expose).toEqual({
			container: 'web',
			port: 8080
		});
		expect(
			settingsRequest({ ...structuredClone(initial), container: 'db' }, initial, 'test.local', 'h').expose
		).toEqual({ container: 'db', port: 80 });
		// servis koji dobiva domenu treba izloženi kontejner
		expect(
			settingsRequest({ ...structuredClone(initial), domainInput: 'db' }, initial, 'test.local', 'h').expose
		).toEqual({ container: 'web', port: 80 });
	});

	it('vlastita domena se šalje cijela i nikad joj se ne dodaje bazna', () => {
		for (const d of ['www.drugi.hr', 'a.b.test.local', 'test.local']) {
			const i = initialSettings({ ...detail, spec: { ...detail.spec, domain: d } }, containers, 'test.local');
			expect(i).toMatchObject({ custom: true, domainInput: d });
			expect(draftDomain(i, 'test.local')).toBe(d);
		}
		const initial = initialSettings(detail, containers, 'test.local');
		const draft = { ...structuredClone(initial), custom: true, domainInput: 'Shop.Example.org ' };
		expect(domainError(draft, 'test.local')).toBeNull();
		expect(settingsRequest(draft, initial, 'test.local', 'h').domain).toBe('shop.example.org');

		// u načinu bazne domene točka nije dopuštena (ne nastaje x.drugi.hr.test.local)
		const dotted = { ...structuredClone(initial), domainInput: 'x.drugi.hr' };
		expect(domainError(dotted, 'test.local')).toBe('servisPostavke.jedanDio');
		expect(domainError({ ...dotted, custom: true, domainInput: '*.drugi.hr' }, 'test.local')).toBe(
			'servisPostavke.domenaNeispravna'
		);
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

		expect(rebased.domainInput).toBe('drugo');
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
	it('neuspjelo učitavanje nakon spremanja: sljedeće spremanje šalje commit spremanja kao HEAD i samo novu razliku', async () => {
		let puts = 0;
		const calls = stub((method, url) => {
			if (url === '/api/nodes') return json([node({ cores: 2, memMb: 4096, diskGb: 50 })]);
			if (method === 'PUT') {
				puts++;
				return json({ commit: puts === 1 ? 'def5678' : 'fed8765', applied: true, applyError: null });
			}
			if (url === '/api/services/app') return json({ error: 'nedostupno' }, 503);
			return undefined;
		});
		render(ServiceSettings, { service: 'app', detail, containers, baseDomain: 'test.local', onsaved: vi.fn() });
		const mem = (await screen.findByLabelText(t('servisPostavke.memorijaZa', { kontejner: 'web' }))) as HTMLInputElement;
		const save = screen.getByRole('button', { name: t('servisPostavke.spremi') }) as HTMLButtonElement;
		await fireEvent.input(mem, { target: { value: '1024' } });
		await fireEvent.click(save);
		await waitFor(() => expect(calls.filter((c) => c.url === '/api/services/app').length).toBe(1));
		await waitFor(() => expect(save.disabled).toBe(true)); // nacrt je nova osnova

		await fireEvent.input(mem, { target: { value: '2048' } });
		await fireEvent.click(save);
		await waitFor(() => expect(puts).toBe(2));
		expect(calls.filter((c) => c.method === 'PUT')[1].body).toMatchObject({
			expectedHead: 'def5678',
			limits: { web: { cpus: 1, memoryMb: 2048 } }
		});
	});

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
			expose: { container: 'web', port: 80 },
			limits: { web: { cpus: 1, memoryMb: 1024 } },
			expectedHead: 'abc1234'
		});
		expect(await screen.findByRole('status')).toHaveTextContent('def5678'.slice(0, 7));
	});

	it('vlastita domena: prekidač, upozorenje za DNS koje ne blokira spremanje', async () => {
		const calls = stub((method, url) => {
			if (url === '/api/nodes') return json([node({ cores: 2, memMb: 4096, diskGb: 50 })]);
			if (url.startsWith('/api/dns/check'))
				return json({
					domain: 'shop.drugi.hr',
					addresses: ['198.51.100.7'],
					edgeAddresses: ['203.0.113.5'],
					pointsToEdge: false,
					error: null
				});
			return undefined;
		});
		render(ServiceSettings, { service: 'app', detail, containers, baseDomain: 'test.local', onsaved: vi.fn() });

		await fireEvent.click(screen.getByLabelText(t('servisPostavke.vlastita')));
		const input = screen.getByLabelText(t('servisPostavke.domena')) as HTMLInputElement;
		// prebacivanje u vlastitu domenu zadržava punu domenu
		expect(input.value).toBe('app.test.local');
		await fireEvent.input(input, { target: { value: 'shop.drugi.hr' } });

		expect(
			await screen.findByText(t('dns.upozorenje', { domena: 'shop.drugi.hr', edge: '203.0.113.5' }))
		).toBeInTheDocument();
		expect(calls.some((c) => c.url === '/api/dns/check?domain=shop.drugi.hr')).toBe(true);
		const save = screen.getByRole('button', { name: t('servisPostavke.spremi') }) as HTMLButtonElement;
		expect(save.disabled).toBe(false);
	});
});

describe('wizardDomain', () => {
	it('vrijednost s točkom je cijela domena, bez točke poddomena bazne', () => {
		expect(wizardDomain('app', 'test.local')).toBe('app.test.local');
		expect(wizardDomain('Shop.Drugi.hr', 'test.local')).toBe('shop.drugi.hr');
		expect(wizardDomain('x.test.local', 'test.local')).toBe('x.test.local');
		expect(wizardDomain(' ', 'test.local')).toBeNull();
	});
});

describe('L4 rute u Postavkama', () => {
	const withL4: ServiceDetail = {
		...detail,
		spec: {
			...detail.spec,
			l4: [{ port: 5433, protocol: 'tcp', container: 'db', containerPort: 5432, tls: 'none', sni: null, hostPort: 18001 }]
		}
	};

	it('nacrt nosi L4 zapise; zahtjev ih šalje samo kad se mijenjaju, bez host porta', () => {
		const initial = initialSettings(withL4, containers, 'test.local');
		expect(initial.l4).toEqual([
			{ port: 5433, protocol: 'tcp', container: 'db', containerPort: 5432, tls: 'none', sni: '' }
		]);
		expect(settingsChanged(initial, initial)).toBe(false);
		expect(settingsRequest(initial, initial, 'test.local', 'h').l4).toBeUndefined();

		const draft = { ...initial, l4: [...initial.l4, { port: 636, protocol: 'tcp' as const, container: 'db', containerPort: 389, tls: 'terminate' as const, sni: 'LDAP.test.local' }] };
		expect(settingsChanged(draft, initial)).toBe(true);
		expect(settingsRequest(draft, initial, 'test.local', 'h').l4).toEqual([
			{ port: 5433, protocol: 'tcp', container: 'db', containerPort: 5432, tls: 'none', sni: null },
			{ port: 636, protocol: 'tcp', container: 'db', containerPort: 389, tls: 'terminate', sni: 'ldap.test.local' }
		]);
		expect(l4PortsChanged(draft, initial)).toEqual({ added: ['636/tcp'], removed: [] });
		// uklanjanje svih: prazan popis
		expect(settingsRequest({ ...initial, l4: [] }, initial, 'test.local', 'h').l4).toEqual([]);
	});

	it('tim: šalje se samo kad se mijenja, prazno ga uklanja', () => {
		const tagged = { ...withL4, spec: { ...withL4.spec, labels: { tim: 'office' } } };
		const initial = initialSettings(tagged, containers, 'test.local');
		expect(initial.team).toBe('office');
		expect(settingsRequest(initial, initial, 'test.local', 'h').team).toBeUndefined();
		expect(settingsChanged({ ...initial, team: ' web ' }, initial)).toBe(true);
		expect(settingsRequest({ ...initial, team: ' web ' }, initial, 'test.local', 'h').team).toBe('web');
		expect(settingsRequest({ ...initial, team: '' }, initial, 'test.local', 'h').team).toBe('');
	});

	it('neispravan zapis blokira spremanje s porukom', () => {
		const initial = initialSettings(withL4, containers, 'test.local');
		expect(l4RowError({ ...initial.l4[0], port: 443 })).toBe('l4.portRezerviran');
		expect(l4RowError({ ...initial.l4[0], containerPort: 0 })).toBe('l4.portKontejnera');
		expect(l4RowError(initial.l4[0])).toBeNull();
	});

	it('teamFieldGatedByAccessAndCreate: tim samo uz svc.access i svc.create; bez klastera samo timovi iz dodjela', async () => {
		stub((method, url) => (url === '/api/nodes' ? json([node({ cores: 4, memMb: 8192, diskGb: 40 })]) : undefined));
		const tagged = { ...withL4, spec: { ...withL4.spec, labels: { tim: 'office' } } };
		const base = { ...session.me!, cluster: [] as string[] };
		const props = { service: 'app', detail: tagged, containers, baseDomain: 'test.local', onsaved: () => {} };

		// svc.access bez svc.create igdje: polje onemogućeno (kontroler bi uvijek odbio)
		session.me = { ...base, services: { app: ['svc.view', 'svc.deploy', 'svc.access'] }, anyService: ['svc.view'] };
		const a = render(ServiceSettings, props);
		expect(screen.getByLabelText(new RegExp(t('servisPostavke.tim')))).toBeDisabled();
		expect(screen.getByText(t('servisPostavke.timBezPrava'))).toBeInTheDocument();
		a.unmount();

		// svc.create samo u timu web: izbor između trenutnog i timova iz dodjela, bez „bez tima“
		session.me = {
			...base,
			services: { app: ['svc.view', 'svc.deploy', 'svc.access'] },
			anyService: ['svc.view', 'svc.create'],
			createTeams: ['web']
		};
		const b = render(ServiceSettings, props);
		const select = screen.getByLabelText(new RegExp(t('servisPostavke.tim'))) as HTMLSelectElement;
		expect(select.tagName).toBe('SELECT');
		expect([...select.options].map((o) => o.value)).toEqual(['office', 'web']);
		b.unmount();

		// svc.create na klasteru: slobodan unos (i prazno)
		session.me = { ...base, cluster: ['svc.create'], services: { app: ['svc.view', 'svc.deploy', 'svc.access'] }, anyService: ['svc.view', 'svc.create'] };
		render(ServiceSettings, props);
		const input = screen.getByLabelText(new RegExp(t('servisPostavke.tim'))) as HTMLInputElement;
		expect(input.tagName).toBe('INPUT');
		expect(input).not.toBeDisabled();
	});

	it('na ne-edge nodeu napominje gubitak komentara u composeu', async () => {
		stub((method, url) => (url === '/api/nodes' ? json([node({ cores: 4, memMb: 8192, diskGb: 40 })]) : undefined));
		render(ServiceSettings, { service: 'app', detail: withL4, containers, baseDomain: 'test.local', onsaved: () => {} });
		expect(await screen.findByTestId('l4-komentari')).toBeInTheDocument();
	});

	it('spremanje koje mijenja L4 portove traži potvrdu rekreacije Caddyja', async () => {
		const calls = stub((method, url) => {
			if (url === '/api/nodes') return json([node({ cores: 4, memMb: 8192, diskGb: 40 })]);
			if (method === 'PUT') return json({ commit: 'c0ffee1', applied: true, applyError: null, warnings: [] });
			if (url === '/api/services/app') return json(withL4);
			return undefined;
		});
		render(ServiceSettings, { service: 'app', detail: withL4, containers, baseDomain: 'test.local', onsaved: () => {} });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPostavke.l4Dodaj') }));
		const ports = screen.getAllByLabelText(t('l4.port')) as HTMLInputElement[];
		await fireEvent.input(ports[1], { target: { value: '1883' } });
		const cports = screen.getAllByLabelText(t('servisPostavke.l4PortKontejnera')) as HTMLInputElement[];
		await fireEvent.input(cports[1], { target: { value: '1883' } });
		await fireEvent.click(screen.getByRole('button', { name: t('servisPostavke.spremi') }));
		expect(await screen.findByText(t('l4.potvrdaRekreacije', { promjena: '+1883/tcp' }))).toBeInTheDocument();
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('l4.potvrdaDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!;
		expect((put.body as { l4: unknown[] }).l4).toHaveLength(2);
	});
});

describe('DnsWarning', () => {
	it('ništa ne prikazuje kad domena pokazuje na edge', async () => {
		const calls = stub(() =>
			json({ domain: 'a.test.local', addresses: ['203.0.113.5'], edgeAddresses: ['203.0.113.5'], pointsToEdge: true })
		);
		const { container } = render(DnsWarning, { domain: 'a.test.local', delay: 0 });
		await waitFor(() => expect(calls.length).toBe(1));
		expect(container.querySelector('.note')).toBeNull();
	});
});
