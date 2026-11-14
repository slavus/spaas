import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import type { NodeSummary } from '#lib/api.ts';
import { t } from '#lib/i18n/t.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/profiles'), params: {} } }));

const {
	filterNodes,
	handshakeAge,
	labelOptions,
	parseLabels,
	placement,
	profileBody,
	rollingOrder,
	sortNodes,
	nodeLed,
	loadLevel,
	modeLed,
	stableOrder,
	sshCommand,
	sshFingerprint,
	visibleRange,
	rackCpuLabel
} = await import('./nodes');
const { default: NodeWizard } = await import('./NodeWizard.svelte');
const { default: RollingUpdate } = await import('./RollingUpdate.svelte');
const { default: NodeSecurity } = await import('./NodeSecurity.svelte');
const { default: NodeProfile } = await import('./NodeProfile.svelte');
const { default: NodeHardening } = await import('./NodeHardening.svelte');
const { default: ProfilesPage } = await import('../../routes/settings/profiles/+page.svelte');
const { default: KeysPage } = await import('../../routes/settings/keys/+page.svelte');

function node(name: string, over: Partial<NodeSummary> = {}): NodeSummary {
	return { name, address: `198.51.100.${name.length}`, edge: false, basePath: '/services', services: [], ...over };
}

type Call = { method: string; url: string; body: unknown; headers: Record<string, string> };

function json(body: unknown, status = 200) {
	return new Response(body === undefined ? null : JSON.stringify(body), { status });
}

/** fetch prema tablici `METHOD url` → odgovor; zapisuje pozive. */
function stub(routes: Record<string, (body: unknown) => Response>): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit = {}) => {
			const method = init.method ?? 'GET';
			const raw = init.body === undefined ? null : String(init.body);
			let body: unknown = raw;
			try {
				body = raw === null ? null : JSON.parse(raw);
			} catch {
				// YAML ili tekst
			}
			calls.push({ method, url, body, headers: (init.headers ?? {}) as Record<string, string> });
			const h = routes[`${method} ${url}`];
			return h ? h(body) : json({ error: `nema rute ${method} ${url}` }, 404);
		})
	);
	return calls;
}

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
});

const PROFILES = [
	{ name: 'base', builtin: true, inRepo: false, description: 'obavezna osnova', usedBy: ['edge', 'n1'] },
	{ name: 'db', builtin: true, inRepo: false, description: 'baze', usedBy: [] },
	{ name: 'edge', builtin: true, inRepo: false, description: 'edge node', usedBy: ['edge'] },
	{ name: 'tools', builtin: true, inRepo: true, description: 'alati', usedBy: ['n1'] }
];

describe('popis nodeova', () => {
	const nodes = [
		node('fsn01', { edge: true, labels: { zone: 'fsn' }, wgIp: '10.10.0.1' }),
		node('fsn02', { labels: { zone: 'fsn', db: '' }, address: '203.0.113.7' }),
		node('hel01', { labels: { zone: 'hel' } })
	];

	it('nodesListFiltersByLabel', () => {
		expect(labelOptions(nodes)).toEqual(['db', 'zone=fsn', 'zone=hel']);
		expect(filterNodes(nodes, { q: '', label: 'zone=fsn' }).map((n) => n.name)).toEqual(['fsn01', 'fsn02']);
		expect(filterNodes(nodes, { q: '', label: 'db' }).map((n) => n.name)).toEqual(['fsn02']);
		// pretraga po imenu, adresi i wg IP-u
		expect(filterNodes(nodes, { q: '203.0.113', label: '' }).map((n) => n.name)).toEqual(['fsn02']);
		expect(filterNodes(nodes, { q: 'HEL', label: '' }).map((n) => n.name)).toEqual(['hel01']);
		expect(filterNodes(nodes, { q: '10.10.0.1', label: 'zone=fsn' }).map((n) => n.name)).toEqual(['fsn01']);
	});

	it('oznake iz polja čarobnjaka: ključ=vrijednost ili samo ključ', () => {
		expect(parseLabels(' zone=fsn, db ,, tier = gold ')).toEqual({ zone: 'fsn', db: '', tier: 'gold' });
		expect(parseLabels('')).toEqual({});
	});

	it('sortiranje po slobodnom RAM-u i ažuriranjima', () => {
		const ns = [
			node('a', { memAvailableMb: 1000, updates: { available: 1, security: 0, rebootRequired: false, checkedAt: null } }),
			node('b', { memAvailableMb: 9000 }),
			node('c', { memAvailableMb: null, updates: { available: 5, security: 2, rebootRequired: true, checkedAt: null } })
		];
		expect(sortNodes(ns, 'free').map((n) => n.name)).toEqual(['b', 'a', 'c']);
		expect(sortNodes(ns, 'updates').map((n) => n.name)).toEqual(['c', 'a', 'b']);
		expect(sortNodes(ns, 'name').map((n) => n.name)).toEqual(['a', 'b', 'c']);
		const issues = { b: [{ kind: 'wg-handshake', severity: 'error', message: 'x' }] };
		expect(sortNodes(ns, 'attention', issues)[0].name).toBe('b');
	});

	it('virtualizirani popis crta samo vidljive retke', () => {
		expect(visibleRange(0, 520, 52, 300, 5)).toEqual({ start: 0, end: 15 });
		expect(visibleRange(5200, 520, 52, 300, 5)).toEqual({ start: 95, end: 115 });
		expect(visibleRange(99999, 520, 52, 300, 5)).toEqual({ start: 285, end: 300 });
	});

	it('starost handshakea', () => {
		expect(handshakeAge(12)).toBe(t('nodeovi.hsPrije', { v: t('vrijeme.s', { n: 12 }) }));
		expect(handshakeAge(600)).toBe(t('nodeovi.hsPrije', { v: t('vrijeme.min', { n: 10 }) }));
		expect(handshakeAge(null)).toBe(t('nodeovi.hsNikad'));
	});
});

describe('naredbe i smještaj', () => {
	it('copySshCommand', async () => {
		expect(sshCommand(node('n1', { address: '203.0.113.5', sshPort: 2222, sshUser: 'root' }))).toBe(
			'ssh -p 2222 root@203.0.113.5'
		);
		// stariji zapis bez porta i korisnika
		expect(sshCommand(node('n2', { address: '203.0.113.6' }))).toBe('ssh -p 22 root@203.0.113.6');
	});

	it('placementRecommendsMostFreeRamExcludingEdge', () => {
		const ns = [
			node('edge', { edge: true, memAvailableMb: 30000, memTotalMb: 32000 }),
			node('n1', { memAvailableMb: 4000, memTotalMb: 8000 }),
			node('n2', { memAvailableMb: 12000, memTotalMb: 16000 }),
			node('n3', { memAvailableMb: null }),
			node('n4', { memAvailableMb: 64000, provisioning: 'running' })
		];
		const p = placement(ns, false);
		expect(p.recommended).toBe('n2');
		expect(p.choices.map((c) => c.name)).toEqual(['n2', 'n1', 'n3']);
		expect(p.edgeExcluded).toBe('edge');

		const withEdge = placement(ns, true);
		expect(withEdge.recommended).toBe('edge');
		expect(withEdge.choices[0]).toMatchObject({ name: 'edge', edge: true });
		expect(withEdge.edgeExcluded).toBeNull();
	});

	it('cordonedNodeNotRecommended', () => {
		const ns = [
			node('n1', { memAvailableMb: 4000 }),
			node('n2', { memAvailableMb: 12000, schedulable: false }),
			node('n3', { memAvailableMb: null })
		];
		const p = placement(ns, false);
		// najviše slobodnog RAM-a ima n2, ali je cordoniran: preporuka je n1, a n2 ostaje ponuđen (ručni odabir)
		expect(p.recommended).toBe('n1');
		expect(p.choices.map((c) => c.name)).toEqual(['n2', 'n1', 'n3']);
		expect(p.choices.find((c) => c.name === 'n2')?.cordoned).toBe(true);
		expect(p.choices.find((c) => c.name === 'n1')?.cordoned).toBe(false);
		// nepoznato polje (stariji kontroler) znači da node prima servise
		expect(placement([node('n4', { memAvailableMb: 1 })], false).choices[0].cordoned).toBe(false);
		// svi cordonirani: nema preporuke
		expect(placement([node('n5', { schedulable: false })], false).recommended).toBeNull();
	});

	it('rollingOrder: prvo bez servisa, pa sa servisima, edge zadnji', () => {
		const ns = [
			node('edge', { edge: true, services: ['caddy-app'] }),
			node('n1', { services: ['wiki'] }),
			node('n2'),
			node('n3')
		];
		expect(rollingOrder(ns, ['edge', 'n1', 'n2'])).toEqual([
			{ group: 'idle', nodes: ['n2'] },
			{ group: 'services', nodes: ['n1'] },
			{ group: 'edge', nodes: ['edge'] }
		]);
	});

	it('profileBody: base i edge se ne šalju', () => {
		expect(profileBody(['base', 'edge', 'tools', 'db'], 'nvtop, lm_sensors  htop', ' ')).toEqual({
			profiles: ['tools', 'db'],
			extraPackages: ['nvtop', 'lm_sensors', 'htop'],
			hook: null
		});
	});
});

/** Čarobnjak do koraka 3 (novi server, lozinka); `agent`: način rada agent umjesto zadanog SSH-a. */
async function walkWizard(password: string, check: string[] = [], agent = false) {
	render(NodeWizard);
	if (agent) await fireEvent.click(screen.getByRole('radio', { name: t('nacinRada.agent') }));
	await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.ime'))), { target: { value: 'fsn25' } });
	await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.25' } });
	await fireEvent.input(screen.getByLabelText(t('noviNode.oznake'), { exact: false }), {
		target: { value: 'zone=fsn, general' }
	});
	const pw = screen.getByLabelText(new RegExp(t('noviNode.lozinka'))) as HTMLInputElement;
	expect(pw.type).toBe('password');
	expect(pw.getAttribute('autocomplete')).toBe('off');
	await fireEvent.input(pw, { target: { value: password } });
	await fireEvent.click(screen.getByRole('button', { name: t('noviNode.provjeri') }));
	await fireEvent.click(await screen.findByLabelText(t('noviNode.otisakOdgovara')));
	await fireEvent.click(screen.getByRole('button', { name: t('noviNode.dalje') }));
	// korak 2: profili
	await screen.findByText(t('noviNode.profiliOpis'), { exact: false });
	for (const p of check) await fireEvent.click(screen.getByRole('checkbox', { name: new RegExp(`^${p}`) }));
	// Dalje čeka pregled skripte za trenutni izbor profila
	const next = screen.getByRole('button', { name: t('noviNode.dalje') });
	await waitFor(() => expect(next).toBeEnabled());
	await fireEvent.click(next);
	await screen.findByRole('button', { name: t('noviNode.pripremi') });
}

const WIZARD_ROUTES: Record<string, (body: unknown) => Response> = {
	'GET /api/profiles': () => json(PROFILES),
	'GET /api/cluster/ssh-keys/spaas-control': () =>
		json({ name: 'spaas-control', key: 'ssh-ed25519 AAAAC3Nz spaas-control', type: 'ssh-ed25519', bits: null, control: true }),
	'POST /api/nodes/probe': () => json({ fingerprint: 'SHA256:Rk4abc9Qp' }),
	'POST /api/nodes/preview': () => json({ script: '#!/usr/bin/env bash\n# spaas bootstrap\n' }),
	'POST /api/nodes': () => json({ jobId: 'j9' }),
	'GET /api/jobs/j9': () =>
		json({
			id: 'j9',
			title: 'Priprema noda fsn25',
			status: 'running',
			steps: [{ name: 'Spajanje', status: 'running', detail: null }],
			log: '',
			startedAt: '2026-11-09T10:00:00Z',
			finishedAt: null
		})
};

function wizardRoutes() {
	return stub(WIZARD_ROUTES);
}

describe('čarobnjak za node', () => {
	it('passwordNeverRendered', async () => {
		const secret = 'tajna-Lozinka-77';
		const calls = wizardRoutes();
		await walkWizard(secret);
		expect(document.body.innerHTML).not.toContain(secret);

		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.pripremi') }));
		await screen.findByText('Spajanje');

		const post = calls.find((c) => c.method === 'POST' && c.url === '/api/nodes');
		expect(post?.body).toMatchObject({ mode: 'provision', password: secret, name: 'fsn25', hostKey: 'SHA256:Rk4abc9Qp' });
		// lozinka ide samo u zahtjev pripreme
		expect(calls.filter((c) => JSON.stringify(c.body ?? '').includes(secret))).toHaveLength(1);
		expect(document.body.innerHTML).not.toContain(secret);
		for (const i of document.querySelectorAll('input')) expect(i.value).not.toBe(secret);
		expect(screen.getByText(t('noviNode.lozinkaObrisana'))).toBeInTheDocument();
	});

	it('wizardSendsSelectedProfiles', async () => {
		const calls = wizardRoutes();
		await walkWizard('x', ['tools', 'db']);
		// base je zaključan
		const base = screen.queryByRole('checkbox', { name: /^base/ });
		expect(base).toBeNull(); // korak 3: profili više nisu na zaslonu
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.pripremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/nodes')).toBe(true));
		const post = calls.find((c) => c.method === 'POST' && c.url === '/api/nodes')!;
		// redoslijed odabira (tools pa db): kasniji nadjačava
		expect(post.body).toMatchObject({ profiles: ['tools', 'db'], labels: { zone: 'fsn', general: '' }, nodeMode: 'ssh' });
		const preview = calls.filter((c) => c.url === '/api/nodes/preview').at(-1)!;
		expect(preview.body).toMatchObject({ name: 'fsn25', profiles: ['tools', 'db'] });
	});

	it('redoslijed profila je redoslijed korisnika i može se mijenjati (kasniji nadjačava)', async () => {
		const calls = wizardRoutes();
		render(NodeWizard);
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.ime'))), { target: { value: 'fsn25' } });
		await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.25' } });
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.lozinka'))), { target: { value: 'x' } });
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.provjeri') }));
		await fireEvent.click(await screen.findByLabelText(t('noviNode.otisakOdgovara')));
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.dalje') }));
		await fireEvent.click(await screen.findByRole('checkbox', { name: /^tools/ }));
		await fireEvent.click(screen.getByRole('checkbox', { name: /^db/ }));
		expect(screen.getByText(t('profil.kasnijiNadjacava'), { exact: false })).toBeInTheDocument();
		// klik redom: tools pa db; db ide gore
		await fireEvent.click(screen.getByRole('button', { name: t('profil.gore', { p: 'db' }) }));
		const next = screen.getByRole('button', { name: t('noviNode.dalje') });
		await waitFor(() => expect(next).toBeEnabled());
		await fireEvent.click(next);
		await fireEvent.click(await screen.findByRole('button', { name: t('noviNode.pripremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/nodes')).toBe(true));
		expect(calls.find((c) => c.method === 'POST' && c.url === '/api/nodes')!.body).toMatchObject({ profiles: ['db', 'tools'] });
	});

	it('promjena načina pristupa poništava potvrdu otiska', async () => {
		wizardRoutes();
		render(NodeWizard);
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.ime'))), { target: { value: 'fsn25' } });
		await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.25' } });
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.lozinka'))), { target: { value: 'x' } });
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.provjeri') }));
		const confirm = (await screen.findByLabelText(t('noviNode.otisakOdgovara'))) as HTMLInputElement;
		await fireEvent.click(confirm);
		expect(screen.getByRole('button', { name: t('noviNode.dalje') })).toBeEnabled();
		await fireEvent.click(screen.getByRole('radio', { name: t('noviNode.pristupKljuc') }));
		expect((screen.getByLabelText(t('noviNode.otisakOdgovara')) as HTMLInputElement).checked).toBe(false);
		expect(screen.getByText(t('noviNode.ponovnoPotvrdi'))).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('noviNode.dalje') })).toBeDisabled();
	});

	it('otisak host ključa mora biti potvrđen prije nastavka', async () => {
		wizardRoutes();
		render(NodeWizard);
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.ime'))), { target: { value: 'fsn25' } });
		await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.25' } });
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.lozinka'))), { target: { value: 'x' } });
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.provjeri') }));
		const confirm = await screen.findByLabelText(t('noviNode.otisakOdgovara'));
		expect(screen.getByText('SHA256:Rk4abc9Qp')).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('noviNode.dalje') })).toBeDisabled();
		await fireEvent.click(confirm);
		expect(screen.getByRole('button', { name: t('noviNode.dalje') })).toBeEnabled();
		// nova adresa poništava otisak i potvrdu
		await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.26' } });
		expect(screen.queryByText('SHA256:Rk4abc9Qp')).toBeNull();
		expect(screen.getByRole('button', { name: t('noviNode.dalje') })).toBeDisabled();
	});

	it('postojeći server: bez profila i lozinke, prijava ključem, pa posao instalacije', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'POST /api/nodes/probe': (b) =>
				json(
					(b as { hostKey?: string }).hostKey
						? { fingerprint: 'SHA256:old', access: true, os: 'ubuntu', version: '24.04', family: 'debian', supported: true, cpu: 2, memMb: 4096, diskGb: 80 }
						: { fingerprint: 'SHA256:old' }
				),
			'POST /api/nodes': () => json({ commit: 'c1', jobId: 'j5' }),
			'GET /api/jobs/j5': () =>
				json({ id: 'j5', title: 'spaas-node na old1', status: 'ok', steps: [], log: '', startedAt: '', finishedAt: '' })
		});
		render(NodeWizard);
		await fireEvent.click(screen.getByRole('radio', { name: t('noviNode.nacinPostojeci') }));
		expect(screen.queryByLabelText(new RegExp(t('noviNode.lozinka')))).toBeNull();
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.ime'))), { target: { value: 'old1' } });
		await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.9' } });
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.provjeri') }));
		await fireEvent.click(await screen.findByLabelText(t('noviNode.otisakOdgovara')));
		expect(await screen.findByText(/ubuntu 24.04/)).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.dalje') }));
		await fireEvent.click(await screen.findByRole('button', { name: t('noviNode.dodajPostojeci') }));
		expect(await screen.findByRole('link', { name: t('posao.otvori') })).toHaveAttribute('href', '/jobs/j5');
		const post = calls.find((c) => c.method === 'POST' && c.url === '/api/nodes')!;
		expect(post.body).not.toHaveProperty('mode');
		expect(post.body).not.toHaveProperty('password');
		// postojeći server dobiva agent način tek na nodeu (nakon WireGuarda)
		expect(post.body).not.toHaveProperty('nodeMode');
	});

	it('wizardSendsNodeMode: zadano samo SSH; agent u pregledu i u zahtjevu, upozorenja uz posao', async () => {
		const warned = stub({
			...WIZARD_ROUTES,
			'POST /api/nodes': () =>
				json({ jobId: 'j9', warnings: [{ code: 'AGENT_PORT_PUBLIC', message: 'port agenta 7080 je dostupan izvana' }] })
		});
		const first = render(NodeWizard);
		const ssh = screen.getByRole('radio', { name: t('nacinRada.ssh') }) as HTMLInputElement;
		expect(ssh.checked).toBe(true);
		// postojeći server: izbor načina nije ponuđen, nego uputa
		await fireEvent.click(screen.getByRole('radio', { name: t('noviNode.nacinPostojeci') }));
		expect(screen.queryByRole('radio', { name: t('nacinRada.agent') })).toBeNull();
		expect(screen.getByText(t('nacinRada.postojeci'))).toBeInTheDocument();
		first.unmount();

		await walkWizard('x', [], true);
		expect(screen.getByText(t('nacinRada.pregledAgent'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.pripremi') }));
		await waitFor(() => expect(warned.some((c) => c.method === 'POST' && c.url === '/api/nodes')).toBe(true));
		expect(warned.find((c) => c.method === 'POST' && c.url === '/api/nodes')!.body).toMatchObject({
			mode: 'provision',
			nodeMode: 'agent'
		});
		expect(await screen.findByText('port agenta 7080 je dostupan izvana', { exact: false })).toBeInTheDocument();
	});

	it('base je u koraku profila zaključan i označen', async () => {
		wizardRoutes();
		render(NodeWizard);
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.ime'))), { target: { value: 'fsn25' } });
		await fireEvent.input(screen.getByLabelText(t('noviNode.adresa')), { target: { value: '203.0.113.25' } });
		await fireEvent.input(screen.getByLabelText(new RegExp(t('noviNode.lozinka'))), { target: { value: 'x' } });
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.provjeri') }));
		await fireEvent.click(await screen.findByLabelText(t('noviNode.otisakOdgovara')));
		await fireEvent.click(screen.getByRole('button', { name: t('noviNode.dalje') }));
		const base = (await screen.findByRole('checkbox', { name: /^base/ })) as HTMLInputElement;
		expect(base.checked).toBe(true);
		expect(base.disabled).toBe(true);
	});
});

describe('postupno ažuriranje', () => {
	it('rollingUpdateOrderShown', async () => {
		const upd = { available: 3, security: 1, rebootRequired: false, checkedAt: null };
		const ns = [
			node('edge', { edge: true, services: ['app'], updates: upd }),
			node('n1', { services: ['wiki'], updates: upd }),
			node('n2', { updates: upd }),
			node('n3')
		];
		const calls = stub({ 'POST /api/nodes/update': () => json({ jobId: 'r1' }) });
		render(RollingUpdate, { nodes: ns, selected: ['edge', 'n1', 'n2'], mode: 'rolling', onclose: () => {} });

		const order = screen.getByRole('list', { name: t('azuriranje.redoslijed') });
		const text = order.textContent ?? '';
		expect(text.indexOf('n2')).toBeLessThan(text.indexOf('n1'));
		expect(text.indexOf('n1')).toBeLessThan(text.indexOf('edge'));
		expect(within(order).getByText(t('azuriranje.grupa.edge'), { exact: false })).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('radio', { name: '2' }));
		await fireEvent.click(screen.getByRole('button', { name: t('azuriranje.pokreni') }));
		// razorna radnja: najprije potvrda
		expect(calls).toHaveLength(0);
		await fireEvent.click(screen.getByRole('button', { name: t('azuriranje.potvrdaDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/r1'));
		expect(calls[0].body).toMatchObject({ nodes: ['edge', 'n1', 'n2'], parallel: 2, backup: true });
	});
});

describe('postupno ažuriranje: nodeovi u pripremi', () => {
	it('node u pripremi (ili s neuspjelom pripremom) nije ponuđen', async () => {
		const upd = { available: 3, security: 0, rebootRequired: false, checkedAt: null };
		const ns = [node('n1', { updates: upd }), node('n2', { updates: upd, provisioning: 'failed' })];
		render(RollingUpdate, { nodes: ns, selected: ['n1', 'n2'], mode: 'rolling', onclose: () => {} });
		const n2 = screen.getByRole('checkbox', { name: /^n2/ }) as HTMLInputElement;
		expect(n2.disabled).toBe(true);
		expect(n2.checked).toBe(false);
		expect(screen.getByText(t('nodeovi.priprema.failed'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('azuriranje.svi') }));
		expect(n2.checked).toBe(false);
		expect(screen.getByText(t('azuriranje.odabrano', { n: 1, ukupno: 2 }))).toBeInTheDocument();
	});
});

describe('otisak SSH ključa', () => {
	it('SHA256 otisak kao ssh-keygen -lf', async () => {
		expect(
			await sshFingerprint('ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHAdmwirgr/SokIrqi1GakbgKU4Nz+2l89YjW0Vc9Pgf test')
		).toBe('SHA256:BqOVJpICXTDDkQdbgJN03FWvqZQtI2dcC8QWNha/U5M');
		expect(await sshFingerprint('nije ključ')).toBeNull();
	});
});

describe('sigurnost noda', () => {
	it('unbanSendsJailAndIp', async () => {
		const calls = stub({
			'GET /api/nodes/n1/security': () => json({ node: 'n1', checks: [{ id: 'fail2ban', ok: true, detail: 'fail2ban: active' }] }),
			'GET /api/nodes/n1/fail2ban': () => json({ jails: [{ name: 'sshd', banned: ['198.51.100.7'] }, { name: 'recidive', banned: [] }] }),
			'GET /api/nodes/n1/fail2ban/config': () =>
				json({ path: '/etc/fail2ban/jail.d/spaas.local', exists: true, content: '[sshd]\nenabled = true\n' }),
			'GET /api/cluster/ssh-keys': () => json([]),
			'POST /api/nodes/n1/fail2ban/unban': () => new Response(null, { status: 204 })
		});
		render(NodeSecurity, { node: node('n1') });
		await fireEvent.click(await screen.findByRole('button', { name: t('sigurnost.odbanaj') }));
		expect(calls.some((c) => c.method === 'POST')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('sigurnost.potvrdaUnbanDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
		const post = calls.find((c) => c.method === 'POST')!;
		expect(post.url).toBe('/api/nodes/n1/fail2ban/unban');
		expect(post.body).toEqual({ jail: 'sshd', ip: '198.51.100.7' });
		expect(await screen.findByText('[sshd]', { exact: false })).toBeInTheDocument();
	});
});

describe('drift noda', () => {
	const PROFILE_DRIFT = {
		state: 'drift',
		inSync: false,
		scriptPending: false,
		checkedAt: '2026-11-09T09:00:00Z',
		items: [],
		error: null
	};
	const NODE_DRIFT = {
		kind: 'node',
		subject: 'n1',
		node: 'n1',
		detectedAt: '2026-11-11T10:00:00Z',
		diff: '=== sshd/PasswordAuthentication ===\n- no\n+ yes\n=== packages/htop ===\n- installed\n+ missing\n'
			+ '=== sysctl/vm.swappiness ===\n- 10\n+ 60\n=== /etc/spaas/backup/app.sh ===\n-a\n+b\n',
		files: ['sshd/PasswordAuthentication', 'packages/htop', 'sysctl/vm.swappiness', '/etc/spaas/backup/app.sh'],
		acceptBlocked: null,
		blocked: { 'sshd/PasswordAuthentication': 'sigurnosna postavka; samo pregazi', '/etc/spaas/backup/app.sh': 'generirana datoteka' }
	};

	it('nodeDriftAcceptsSelectedItemsSecurityDisabled', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/n1/profile': () => json(PROFILE_DRIFT),
			'GET /api/drift': () => json([NODE_DRIFT]),
			'POST /api/drift/node/n1/accept': () => json({ commit: 'abc1234def' })
		});
		render(NodeProfile, { node: node('n1', { profiles: [], origin: 'spaas' }) });
		expect(await screen.findByText(t('driftNoda.naslov', { node: 'n1' }))).toBeInTheDocument();
		const sshd = screen.getByRole('checkbox', { name: /sshd\/PasswordAuthentication/ }) as HTMLInputElement;
		const script = screen.getByRole('checkbox', { name: /\/etc\/spaas\/backup\/app\.sh/ }) as HTMLInputElement;
		expect(sshd.disabled && !sshd.checked).toBe(true);
		expect(script.disabled && !script.checked).toBe(true);
		expect(screen.getByText('(sigurnosna postavka; samo pregazi)')).toBeInTheDocument();
		expect(screen.getByText('(generirana datoteka)')).toBeInTheDocument();
		// htop ostaje u gitu kao odstupanje, swappiness ne
		await fireEvent.click(screen.getByRole('checkbox', { name: /sysctl\/vm\.swappiness/ }));
		await fireEvent.click(screen.getByRole('button', { name: t('driftNoda.prihvati') }));
		await waitFor(() => expect(calls.some((c) => c.url === '/api/drift/node/n1/accept')).toBe(true));
		expect(calls.find((c) => c.url === '/api/drift/node/n1/accept')!.body).toMatchObject({ files: ['packages/htop'] });
		// jedna povratna informacija: toast (bez iste poruke u panelu)
		const { toasts, clearToasts } = await import('#lib/toast.svelte.ts');
		const done = t('driftNoda.prihvaceno', { commit: 'abc1234' });
		await waitFor(() => expect(toasts.list.map((x) => x.title)).toContain(done));
		expect(screen.queryByText(done)).toBeNull();
		clearToasts();
	});

	it('nodeDriftOverwriteConfirmsAndOpensJob', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/n1/profile': () => json(PROFILE_DRIFT),
			'GET /api/drift': () => json([{ ...NODE_DRIFT, acceptBlocked: 'nijedna stavka', files: ['sshd/PasswordAuthentication'] }]),
			'POST /api/drift/node/n1/overwrite': () => json({ jobId: 'nd1' })
		});
		goto.mockClear();
		render(NodeProfile, { node: node('n1', { profiles: [], origin: 'spaas' }) });
		const accept = (await screen.findByRole('button', { name: t('driftNoda.prihvati') })) as HTMLButtonElement;
		expect(accept.disabled).toBe(true);
		await fireEvent.click(screen.getByRole('button', { name: t('driftNoda.pregazi') }));
		expect(calls.some((c) => c.method === 'POST')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('driftNoda.pregaziDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/nd1'));
	});

	it('generatedOnlyOverwriteSaysBackupReinstall', async () => {
		stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/n1/profile': () => json(PROFILE_DRIFT),
			'GET /api/drift': () =>
				json([{ ...NODE_DRIFT, files: ['/etc/spaas/backup/app.sh'], acceptBlocked: 'nijedna stavka' }])
		});
		render(NodeProfile, { node: node('n1', { profiles: [], origin: 'spaas' }) });
		await fireEvent.click(await screen.findByRole('button', { name: t('driftNoda.pregazi') }));
		expect(screen.getByText(t('driftNoda.pregaziPotvrdaGenerirane', { node: 'n1' }))).toBeInTheDocument();
	});

	it('adoptedNodeOverwriteShowsHardeningNote', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/edge/profile': () => json(PROFILE_DRIFT),
			'GET /api/drift': () => json([{ ...NODE_DRIFT, subject: 'edge', node: 'edge', files: ['packages/htop'], blocked: {} }]),
			'POST /api/drift/node/edge/overwrite': () => json({ note: 'Preuzeti server: kroz ojačavanje.' })
		});
		render(NodeProfile, { node: node('edge', { profiles: [], origin: 'adopted' }) });
		expect(await screen.findByText(t('driftNoda.preuzetiNapomena'))).toBeInTheDocument();
		const driftReads = () => calls.filter((c) => c.url === '/api/drift').length;
		const before = driftReads();
		await fireEvent.click(screen.getByRole('button', { name: t('driftNoda.pregazi') }));
		expect(screen.getByText(t('driftNoda.pregaziPotvrdaPreuzeti', { node: 'edge' }))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('driftNoda.pregaziDa') }));
		expect(await screen.findByText('Preuzeti server: kroz ojačavanje.', { exact: false })).toBeInTheDocument();
		// bez posla: red drifta se ponovno učitava
		expect(driftReads()).toBe(before + 1);
		expect(screen.getByRole('link', { name: t('driftNoda.ojacavanje') }).getAttribute('href')).toBe('/nodes/edge?tab=hardening');
	});
});

describe('profil noda', () => {
	it('profileCheckboxesSendList', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/n1/profile': () =>
				json({ state: 'in-sync', inSync: true, scriptPending: false, checkedAt: '2026-11-09T09:00:00Z', items: [], error: null }),
			'PUT /api/nodes/n1/profiles': () => json({ commit: 'abc1234def' })
		});
		render(NodeProfile, { node: node('n1', { profiles: ['tools'], extraPackages: ['nvtop'], hook: null }) });
		const base = (await screen.findByRole('checkbox', { name: /^base/ })) as HTMLInputElement;
		expect(base.checked && base.disabled).toBe(true);
		const edge = screen.getByRole('checkbox', { name: /^edge/ }) as HTMLInputElement;
		expect(edge.checked || !edge.disabled).toBe(false);
		await fireEvent.click(screen.getByRole('checkbox', { name: /^db/ }));
		await fireEvent.click(screen.getByRole('checkbox', { name: /^tools/ }));
		await fireEvent.click(screen.getByRole('button', { name: t('profil.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(calls.find((c) => c.method === 'PUT')!.body).toEqual({ profiles: ['db'], extraPackages: ['nvtop'], hook: null });
	});

	it('redoslijed profila noda mijenja se gumbima i šalje se tim redom', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/n1/profile': () =>
				json({ state: 'in-sync', inSync: true, scriptPending: false, checkedAt: null, items: [], error: null }),
			'PUT /api/nodes/n1/profiles': () => json({ commit: 'abc1234def' })
		});
		render(NodeProfile, { node: node('n1', { profiles: ['tools', 'db'], extraPackages: [], hook: null }) });
		await fireEvent.click(await screen.findByRole('button', { name: t('profil.gore', { p: 'db' }) }));
		await fireEvent.click(screen.getByRole('button', { name: t('profil.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(calls.find((c) => c.method === 'PUT')!.body).toMatchObject({ profiles: ['db', 'tools'] });
	});

	it('primjena profila traži potvrdu i vodi na posao', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/nodes/n1/profile': () =>
				json({
					state: 'drift',
					inSync: false,
					scriptPending: false,
					checkedAt: '2026-11-09T09:00:00Z',
					items: [{ step: 'sysctl', item: 'vm.swappiness', want: '10', have: '60', skipped: false, accepted: false }],
					error: null
				}),
			'POST /api/nodes/n1/profile/apply': () => json({ jobId: 'pa1' })
		});
		render(NodeProfile, { node: node('n1', { profiles: [] }) });
		expect(await screen.findByText('vm.swappiness', { exact: false })).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('profil.primijeni') }));
		expect(calls.some((c) => c.method === 'POST')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('profil.potvrdaPrimjeneDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/pa1'));
	});
});

describe('ojačavanje preuzetog servera', () => {
	const view = {
		node: 'old1',
		steps: [
			{ id: 'keys', title: 'Ključevi klastera', state: 'todo', risks: ['Postojeći ključevi se nikad ne brišu.'], requires: [], skippable: true, ready: true, blockedBy: null, backup: null, detail: null, updatedAt: null, audit: null, auditWarnings: null, allowed: null },
			{ id: 'firewall-audit', title: 'Revizija vatrozida', state: 'done', risks: ['Samo čitanje.'], requires: [], skippable: false, ready: true, blockedBy: null, backup: null, detail: null, updatedAt: null,
				audit: [
					{ port: 22, portEnd: 22, proto: 'tcp', sources: ['sshd (stvarni port sshd-a)'], ssh: true, stopped: false },
					{ port: 80, portEnd: 80, proto: 'tcp', sources: ['kontejner web'], ssh: false, stopped: false },
					{ port: 8000, portEnd: 8010, proto: 'tcp', sources: ['kontejner stari'], ssh: false, stopped: true }
				],
				auditWarnings: [], allowed: null },
			{ id: 'firewall-deny', title: 'Vatrozid: deny', state: 'todo', risks: ['Ostali dolazni promet se odbija.'], requires: ['firewall-audit'], skippable: true, ready: true, blockedBy: null, backup: null, detail: null, updatedAt: null, audit: null, auditWarnings: null, allowed: null },
			{ id: 'profile', title: 'Skripta profila', state: 'todo', risks: [], requires: ['keys'], skippable: false, ready: false, blockedBy: 'Korak profile traži keys', backup: null, detail: null, updatedAt: null, audit: null, auditWarnings: null, allowed: null }
		]
	};

	it('hardeningStepsNeedConfirmation', async () => {
		const calls = stub({
			'GET /api/adopt/old1/hardening': () => json(view),
			'POST /api/adopt/old1/hardening/keys': () => json({ jobId: 'h1' }),
			'POST /api/adopt/old1/hardening/firewall-deny': () => json({ jobId: 'h2' })
		});
		render(NodeHardening, { node: 'old1' });
		const run = await screen.findAllByRole('button', { name: t('ojacavanje.pokreni') });
		await fireEvent.click(run[0]);
		// prije potvrde ništa ne ide na kontroler, a rizici su na zaslonu
		expect(calls.filter((c) => c.method === 'POST')).toHaveLength(0);
		const dlg = screen.getByRole('alertdialog');
		expect(within(dlg).getByText('Postojeći ključevi se nikad ne brišu.')).toBeInTheDocument();
		await fireEvent.click(within(dlg).getByRole('button', { name: t('ojacavanje.potvrdaDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/h1'));
		expect(calls.find((c) => c.url.endsWith('/keys'))!.body).toEqual({ confirm: true });

		// deny: popis portova iz revizije; sshd zaključan, odznačeni port se ne šalje
		await fireEvent.click(run[1]);
		const deny = screen.getByRole('alertdialog');
		const ssh = within(deny).getByRole('checkbox', { name: /22\/tcp/ }) as HTMLInputElement;
		expect(ssh.checked && ssh.disabled).toBe(true);
		await fireEvent.click(within(deny).getByRole('checkbox', { name: /8000-8010\/tcp/ }));
		await fireEvent.click(within(deny).getByRole('button', { name: t('ojacavanje.potvrdaDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/h2'));
		expect(calls.find((c) => c.url.endsWith('/firewall-deny'))!.body).toEqual({ confirm: true, ports: ['22/tcp', '80/tcp'] });
	});

	it('deny ponavlja upozorenja revizije i traži izričitu potvrdu za zatvaranje porta u upotrebi', async () => {
		const warned = {
			...view,
			steps: view.steps.map((s) => (s.id === 'firewall-audit' ? { ...s, auditWarnings: ['UDP portovi nisu utvrđeni'] } : s))
		};
		const calls = stub({
			'GET /api/adopt/old1/hardening': () => json(warned),
			'POST /api/adopt/old1/hardening/firewall-deny': () => json({ jobId: 'h3' })
		});
		render(NodeHardening, { node: 'old1' });
		const run = await screen.findAllByRole('button', { name: t('ojacavanje.pokreni') });
		await fireEvent.click(run[1]);
		const dlg = screen.getByRole('alertdialog');
		expect(within(dlg).getByText('UDP portovi nisu utvrđeni')).toBeInTheDocument();
		const go = within(dlg).getByRole('button', { name: t('ojacavanje.potvrdaDa') });
		// zaustavljeni kontejner: zatvaranje bez dodatne potvrde
		await fireEvent.click(within(dlg).getByRole('checkbox', { name: /8000-8010\/tcp/ }));
		expect(go).toBeEnabled();
		// port koji koristi pokrenuti servis: upozorenje i dodatna kvačica
		await fireEvent.click(within(dlg).getByRole('checkbox', { name: /^80\/tcp/ }));
		expect(within(dlg).getByText(t('ojacavanje.zatvaraUpotrebu', { portovi: '80/tcp' }))).toBeInTheDocument();
		expect(go).toBeDisabled();
		await fireEvent.click(within(dlg).getByRole('checkbox', { name: t('ojacavanje.potvrdaZatvaranja') }));
		expect(go).toBeEnabled();
		await fireEvent.click(go);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/h3'));
		expect(calls.find((c) => c.method === 'POST')!.body).toEqual({ confirm: true, ports: ['22/tcp'] });
	});

	it('povratak preskočenog i prekinutog koraka', async () => {
		const v = {
			node: 'old1',
			steps: [
				{ ...view.steps[0], state: 'running', ready: false, backup: '/var/lib/spaas/hardening/keys-1' },
				{ ...view.steps[0], id: 'fail2ban', title: 'fail2ban', state: 'skipped', ready: false, backup: null },
				{ ...view.steps[0], id: 'password-off', title: 'Lozinka', state: 'running', ready: false, backup: null }
			]
		};
		const calls = stub({
			'GET /api/adopt/old1/hardening': () => json(v),
			'POST /api/adopt/old1/hardening/fail2ban/revert': () => json({ jobId: 'r9' })
		});
		render(NodeHardening, { node: 'old1' });
		// prekinut s kopijom i preskočen: vrati; u tijeku bez kopije: ne
		const back = await screen.findAllByRole('button', { name: t('ojacavanje.vrati') });
		expect(back).toHaveLength(2);
		await fireEvent.click(back[1]);
		expect(calls.some((c) => c.method === 'POST')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: t('ojacavanje.potvrdaVratiDa') }));
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/jobs/r9'));
		expect(calls.find((c) => c.method === 'POST')!.body).toEqual({ confirm: true });
	});

	it('korak koji čeka prethodne nema gumb za pokretanje', async () => {
		stub({ 'GET /api/adopt/old1/hardening': () => json(view) });
		render(NodeHardening, { node: 'old1' });
		expect(await screen.findByText('Korak profile traži keys')).toBeInTheDocument();
		// keys i firewall-deny se mogu pokrenuti, revizija se može ponoviti, profile ne
		expect(screen.getAllByRole('button', { name: t('ojacavanje.pokreni') })).toHaveLength(2);
		expect(screen.getByRole('button', { name: t('ojacavanje.ponovi') })).toBeInTheDocument();
	});
});

describe('Postavke → SSH ključevi', () => {
	it('zamjena postojećeg ključa traži potvrdu s objašnjenjem opoziva', async () => {
		const calls = stub({
			'GET /api/cluster/ssh-keys': () =>
				json([{ name: 'hrvoje', key: 'ssh-ed25519 AAAAold hrvoje', type: 'ssh-ed25519', bits: null, control: false }]),
			'PUT /api/cluster/ssh-keys/hrvoje': () => json({ commit: 'c9', jobId: 'k1' })
		});
		render(KeysPage);
		await screen.findByText('hrvoje');
		await fireEvent.input(screen.getByLabelText(new RegExp(t('kljucevi.ime'))), { target: { value: 'hrvoje' } });
		await fireEvent.input(screen.getByLabelText(new RegExp(t('kljucevi.kljuc'))), { target: { value: 'ssh-ed25519 AAAAnew hrvoje' } });
		await fireEvent.click(screen.getByRole('button', { name: t('kljucevi.spremi') }));
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		expect(screen.getByText(t('kljucevi.potvrdaZamjene', { ime: 'hrvoje' }))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('kljucevi.potvrdaZamjeneDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(await screen.findByRole('link', { name: t('posao.otvori') })).toHaveAttribute('href', '/jobs/k1');
	});
});

describe('Postavke → Profili', () => {
	it('nespremljeni YAML se ne odbacuje bez potvrde', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/profiles/base': () => new Response('name: base\n', { status: 200 }),
			'GET /api/profiles/db': () => new Response('description: baze\n', { status: 200 })
		});
		render(ProfilesPage);
		const editor = (await screen.findByRole('textbox', { name: 'profiles/base.yml' })) as HTMLTextAreaElement;
		await waitFor(() => expect(editor.value).toBe('name: base\n'));
		await fireEvent.input(editor, { target: { value: 'name: base\n# izmjena\n' } });
		await fireEvent.click(screen.getByRole('button', { name: /^db/ }));
		expect(screen.getByText(t('profili.potvrdaOdbacivanja', { ime: 'base', novi: 'db' }))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('potvrda.odustani') }));
		expect(editor.value).toBe('name: base\n# izmjena\n');
		expect(calls.some((c) => c.url === '/api/profiles/db')).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: /^db/ }));
		await fireEvent.click(screen.getByRole('button', { name: t('profili.potvrdaOdbacivanjaDa') }));
		expect(await screen.findByRole('textbox', { name: 'profiles/db.yml' })).toBeInTheDocument();
	});

	it('profileEditorShowsValidationErrors', async () => {
		const calls = stub({
			'GET /api/profiles': () => json(PROFILES),
			'GET /api/profiles/base': () => new Response('name: base\npackages:\n  common: [jq]\n', { status: 200 }),
			'PUT /api/profiles/base': () =>
				json({ error: 'neispravan profil', violations: [{ code: 'PROFILE_INVALID', container: null, message: 'packages.common mora biti popis' }] }, 422)
		});
		render(ProfilesPage);
		const editor = (await screen.findByRole('textbox', { name: 'profiles/base.yml' })) as HTMLTextAreaElement;
		await waitFor(() => expect(editor.value).toContain('common: [jq]'));
		await fireEvent.input(editor, { target: { value: 'name: base\npackages:\n  common: jq\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('profili.spremi') }));
		const alert = await screen.findByRole('alert');
		expect(alert).toHaveTextContent('packages.common mora biti popis');
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(put.body).toBe('name: base\npackages:\n  common: jq\n');
		expect(put.headers['Content-Type']).toBe('application/yaml');
	});
});

describe('opterećenje nodeova (metrike)', () => {
	const load = (n: string, cpu: number | null, mem: number | null, disk: number | null, state = 'ok') => ({
		node: n,
		cpu,
		mem,
		disk,
		state
	});

	it('nodesSortedByLoad: najveći od CPU-a, RAM-a i diska prvi, bez podataka na kraju', () => {
		const ns = [node('a'), node('b'), node('c'), node('d')];
		const loads = {
			a: load('a', 10, 20, 30),
			b: load('b', 5, 90, 10),
			c: load('c', null, null, null, 'unreachable'),
			d: load('d', 50, 40, 60)
		};
		expect(sortNodes(ns, 'load', {}, loads).map((n) => n.name)).toEqual(['b', 'd', 'a', 'c']);
		expect(loadLevel(loads.b)).toBe(90);
		expect(loadLevel(undefined)).toBeNull();
	});

	it('nodeLedOrangeAboveThreshold: iznad 75 % narančasto, nedostupan crveno', () => {
		expect(nodeLed(node('a'), [], load('a', 10, 20, 30))).toBe('ok');
		expect(nodeLed(node('a'), [], load('a', 10, 20, 80))).toBe('warn');
		expect(nodeLed(node('a'), [], load('a', 76, 20, 30))).toBe('warn');
		expect(nodeLed(node('a'), [], load('a', null, null, null, 'unreachable'))).toBe('err');
		// pragovi noda iz monitoring.yml: CPU 80 % ispod praga 90 je u redu, disk prema pragu upozorenja
		const th = { cpu: 90, mem: 75, disk: 85, diskCritical: 95, cpuWindowMinutes: 5 };
		expect(nodeLed(node('a'), [], load('a', 80, 20, 30), th)).toBe('ok');
		expect(nodeLed(node('a'), [], load('a', 10, 20, 86), th)).toBe('warn');
		// bez metrika kao prije: samo pažnja
		expect(nodeLed(node('a'), [{ kind: 'k', severity: 'error', message: 'm' }])).toBe('err');
	});
});

describe('način rada noda', () => {
	it('modeLedStates: SSH ugašen, agent zelen do 60 s od pusha, zatim (ili bez pusha) narančast', () => {
		const now = Date.parse('2026-11-16T10:00:00Z');
		const ago = (s: number) => new Date(now - s * 1000).toISOString();
		expect(modeLed('ssh', null, now)).toBe('off');
		expect(modeLed('ssh', ago(2), now)).toBe('off');
		expect(modeLed('agent', ago(5), now)).toBe('ok');
		expect(modeLed('agent', ago(30), now)).toBe('ok');
		// između 30 i 60 s ostaje prethodno stanje (zeleno): jedan izgubljen push ne pali upozorenje
		expect(modeLed('agent', ago(45), now)).toBe('ok');
		expect(modeLed('agent', ago(60), now)).toBe('ok');
		expect(modeLed('agent', ago(61), now)).toBe('warn');
		expect(modeLed('agent', null, now)).toBe('warn');
		expect(modeLed('agent', 'nije-datum', now)).toBe('warn');
		// sat preglednika malo iza poslužitelja: push „iz budućnosti“ je svjež
		expect(modeLed('agent', ago(-20), now)).toBe('ok');
	});

	it('nodesFilterByMode: filter po načinu uz oznaku i pretragu', () => {
		const ns = [node('a1', { mode: 'agent' }), node('s1', { mode: 'ssh' }), node('old')];
		expect(filterNodes(ns, { q: '', label: '', mode: 'agent' }).map((n) => n.name)).toEqual(['a1']);
		// node bez polja (stariji kontroler) je SSH
		expect(filterNodes(ns, { q: '', label: '', mode: 'ssh' }).map((n) => n.name)).toEqual(['s1', 'old']);
		expect(filterNodes(ns, { q: '', label: '', mode: '' })).toHaveLength(3);
		expect(filterNodes(ns, { q: 'a', label: '' })).toHaveLength(1);
	});
});

describe('stableOrder', () => {
	it('pod kursorom isti skup nodeova zadržava redoslijed; izvan njega novo sortiranje', () => {
		const a = node('a');
		const b = node('b');
		expect(stableOrder(['a', 'b'], [b, a], true).map((n) => n.name)).toEqual(['a', 'b']);
		expect(stableOrder(['a', 'b'], [b, a], false).map((n) => n.name)).toEqual(['b', 'a']);
		// promijenjen skup (novi node): novo sortiranje i pod kursorom
		expect(stableOrder(['a'], [b, a], true).map((n) => n.name)).toEqual(['b', 'a']);
	});
});

describe('rackCpuLabel', () => {
	it('s poznatim brojem jezgri navodi jezgre, bez njega samo CPU (ne „? cores“)', () => {
		expect(rackCpuLabel(4)).toBe(t('node.rackCpu', { n: 4 }));
		expect(rackCpuLabel(null)).toBe('CPU');
		expect(rackCpuLabel(undefined)).toBe('CPU');
	});
});
