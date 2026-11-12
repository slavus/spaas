import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import { session } from '#lib/session.svelte.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/routes'), params: {} } }));

const {
	createPeer,
	deviceConfig,
	generateKeyPair,
	handshakeLabel,
	keepaliveValue,
	parseHeaders,
	parseSubnets,
	probeLabel
} = await import('./routes');
const { default: Page } = await import('../routes/routes/+page.svelte');

type Call = { method: string; url: string; body: string };

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

/** Oznaka polja koja počinje prijevodom (iza nje je pomoćni tekst u <small>). */
const label = (key: string) => new RegExp('^' + t(key).replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));

function stub(route: (method: string, url: string, body: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			const body = typeof init?.body === 'string' ? init.body : '';
			calls.push({ method, url, body });
			return route(method, url, body) ?? json({});
		})
	);
	return calls;
}

const EDGE_PUB = 'E'.repeat(43) + '=';

function peerSaved(publicKey: string) {
	return {
		peer: {
			name: 'nas',
			publicKey,
			ip: '10.10.0.7',
			allowedIps: ['10.10.0.7/32', '192.168.7.0/24'],
			endpoint: null,
			keepalive: 25
		},
		edgePublicKey: EDGE_PUB,
		edgeEndpoint: '203.0.113.1',
		edgeIp: '10.10.0.1',
		commit: 'abcdef1234567',
		applyError: null
	};
}

const overview = {
	head: 'h1',
	baseDomain: 'test.local',
	edgeNode: 'edge',
	routes: [
		{
			name: 'stari-vps',
			domain: 'vps.test.local',
			upstream: 'https://198.51.100.7:8443',
			tlsSkipVerify: true,
			via: 'direct',
			peer: null,
			headers: null,
			basicAuthUser: 'ana',
			allowPrivate: false,
			snippet: '@route_stari-vps host vps.test.local\n',
			excluded: null
		}
	],
	peers: [
		{
			name: 'kamera',
			publicKey: 'K'.repeat(43) + '=',
			ip: '10.10.0.9',
			subnets: [],
			endpoint: null,
			keepalive: 25,
			handshakeAge: 75,
			usedBy: []
		}
	],
	handshakeError: null
};

beforeEach(() => {
	vi.unstubAllGlobals();
});

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('vanjski peer', () => {
	it('privateKeyNeverSentToController: privatni ključ ostaje u pregledniku, na kontroler ide samo javni', async () => {
		let sentKey = '';
		const calls = stub((method, url, body) => {
			if (method === 'PUT' && url === '/api/wg/external/nas') {
				sentKey = JSON.parse(body).publicKey;
				return json(peerSaved(sentKey));
			}
		});
		const r = await createPeer(
			'nas',
			{ subnets: ['192.168.7.0/24'], endpoint: null, keepalive: 25, allowPublic: false },
			'h1'
		);
		expect(r.privateKey).toMatch(/^[A-Za-z0-9+/]{43}=$/);
		expect(sentKey).toMatch(/^[A-Za-z0-9+/]{43}=$/);
		expect(sentKey).not.toBe(r.privateKey);
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(JSON.parse(put.body)).toEqual({
			publicKey: sentKey,
			subnets: ['192.168.7.0/24'],
			endpoint: null,
			keepalive: 25,
			allowPublic: false,
			expectedHead: 'h1'
		});
		for (const c of calls) {
			expect(c.body).not.toContain(r.privateKey!);
			expect(c.url).not.toContain(encodeURIComponent(r.privateKey!));
		}
		expect(r.config).toContain(`PrivateKey = ${r.privateKey}`);
		expect(r.config).toContain(`PublicKey = ${EDGE_PUB}`);
		expect(r.config).toContain('Endpoint = 203.0.113.1:51820');
		// samo edge kroz tunel (nodeovi ne razgovaraju međusobno)
		expect(r.config).toContain('AllowedIPs = 10.10.0.1/32');
		expect(r.config).toContain('Address = 10.10.0.7/32');
	});

	it('par ključeva: javni ključ odgovara privatnom (X25519)', async () => {
		const kp = await generateKeyPair();
		const raw = Uint8Array.from(atob(kp.privateKey), (c) => c.charCodeAt(0));
		const b64url = (b: Uint8Array) =>
			btoa(String.fromCharCode(...b)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
		const pub = Uint8Array.from(atob(kp.publicKey), (c) => c.charCodeAt(0));
		const key = await crypto.subtle.importKey(
			'jwk',
			{ kty: 'OKP', crv: 'X25519', d: b64url(raw), x: b64url(pub) },
			{ name: 'X25519' },
			true,
			['deriveBits']
		);
		expect(key.type).toBe('private');
		expect(raw.length).toBe(32);
		expect(pub.length).toBe(32);
	});

	it('zalijepljen javni ključ: konfiguracija bez privatnog ključa (upisuje ga korisnik)', async () => {
		const own = 'O'.repeat(43) + '=';
		const calls = stub((method) => (method === 'PUT' ? json(peerSaved(own)) : undefined));
		const r = await createPeer('nas', { subnets: [], endpoint: null, keepalive: null, allowPublic: false }, 'h1', own);
		expect(JSON.parse(calls[0].body).publicKey).toBe(own);
		expect(r.privateKey).toBeNull();
		expect(r.config).toContain('PrivateKey = <');
	});

	it('wg0.conf uređaja: edge je jedini peer', () => {
		const c = deviceConfig({
			privateKey: 'P'.repeat(43) + '=',
			ip: '10.10.0.7',
			edgePublicKey: EDGE_PUB,
			edgeEndpoint: '203.0.113.1',
			edgeIp: '10.10.0.1',
			keepalive: 25
		});
		expect(c).toBe(
			'[Interface]\n' +
				`PrivateKey = ${'P'.repeat(43)}=\n` +
				'Address = 10.10.0.7/32\n\n' +
				'[Peer]\n' +
				`PublicKey = ${EDGE_PUB}\n` +
				'Endpoint = 203.0.113.1:51820\n' +
				'AllowedIPs = 10.10.0.1/32\n' +
				'PersistentKeepalive = 25\n'
		);
	});

	it('podmreže i zaglavlja iz teksta, oznake handshakea i dosega', () => {
		expect(parseSubnets(' 192.168.7.0/24\n\n10.20.0.0/16 , 172.30.1.0/24')).toEqual([
			'192.168.7.0/24',
			'10.20.0.0/16',
			'172.30.1.0/24'
		]);
		expect(parseHeaders('X-A: 1\n\nX-B:  dva  ')).toEqual({ 'X-A': '1', 'X-B': 'dva' });
		expect(parseHeaders('')).toBeNull();
		expect(handshakeLabel(null)).toBe(t('rute.handshakeNikad'));
		expect(handshakeLabel(42)).toBe(t('rute.handshakeS', { n: 42 }));
		expect(handshakeLabel(125)).toBe(t('rute.handshakeMin', { n: 2 }));
		expect(probeLabel({ httpCode: 200, error: null })).toBe(t('rute.dosegKod', { kod: 200 }));
		expect(probeLabel({ httpCode: null, error: 'timeout' })).toBe(t('rute.dosegGreska.timeout'));
		expect(t('rute.dosegGreska.timeout')).not.toBe('rute.dosegGreska.timeout');
	});
});

describe('stranica Rute', () => {
	it('popis ruta i peerova s handshakeom, provjera dosega i brisanje uz potvrdu', async () => {
		const calls = stub((method, url) => {
			if (method === 'GET' && url === '/api/routes') return json(overview);
			if (method === 'POST' && url === '/api/routes/stari-vps/probe') return json({ httpCode: 302, error: null });
			if (method === 'DELETE') return json({ commit: 'c2', applied: true, applyError: null });
		});
		render(Page);
		expect(await screen.findByText('vps.test.local')).toBeInTheDocument();
		expect(screen.getByText('https://198.51.100.7:8443')).toBeInTheDocument();
		expect(screen.getByText(t('rute.handshakeMin', { n: 1 }))).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('rute.provjeri') }));
		expect(await screen.findByText(t('rute.dosegKod', { kod: 302 }))).toBeInTheDocument();

		const row = screen.getByText('vps.test.local').closest('tr')!;
		await fireEvent.click(within(row).getByRole('button', { name: t('rute.obrisi') }));
		expect(calls.some((c) => c.method === 'DELETE')).toBe(false);
		const dialog = await screen.findByRole('alertdialog');
		await fireEvent.click(within(dialog).getByRole('button', { name: t('rute.obrisiDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.url === '/api/routes/stari-vps')).toBe(true));
		expect(JSON.parse(calls.find((c) => c.method === 'DELETE')!.body)).toEqual({ expectedHead: 'h1' });
	});

	it('routesActionsNeedClusterSettings: s node.view samo pregled; u „prikaži kao“ onemogućeno', async () => {
		stub((method, url) => (method === 'GET' && url === '/api/routes' ? json(overview) : undefined));
		session.me = { ...session.me!, cluster: ['node.view'], anyService: [] };
		const first = render(Page);
		expect(await screen.findByText('vps.test.local')).toBeInTheDocument();
		for (const key of ['rute.provjeri', 'rute.uredi', 'rute.obrisi', 'rute.novaRuta', 'rute.noviPeer', 'l4.nova']) {
			expect(screen.queryByRole('button', { name: t(key) })).toBeNull();
		}
		first.unmount();

		session.me = { ...session.me!, cluster: ['node.view', 'cluster.settings'], viewAs: 'ana' };
		render(Page);
		expect(await screen.findByText('vps.test.local')).toBeInTheDocument();
		expect(screen.getByRole('button', { name: t('rute.novaRuta') })).toBeDisabled();
		for (const b of screen.getAllByRole('button', { name: t('rute.obrisi') })) expect(b).toBeDisabled();
	});

	it('novi peer: konfiguracija s privatnim ključem prikazana jednom, ključ nije poslan', async () => {
		let sentKey = '';
		const calls = stub((method, url, body) => {
			if (method === 'GET' && url === '/api/routes') return json(overview);
			if (method === 'PUT' && url === '/api/wg/external/nas') {
				sentKey = JSON.parse(body).publicKey;
				return json(peerSaved(sentKey));
			}
		});
		render(Page);
		await screen.findByText('vps.test.local');
		await fireEvent.click(screen.getByRole('button', { name: t('rute.noviPeer') }));
		await fireEvent.input(screen.getByLabelText(t('rute.imePeera')), { target: { value: 'nas' } });
		await fireEvent.input(screen.getByLabelText(label('rute.podmreze')), { target: { value: '192.168.7.0/24' } });
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiPeer') }));
		const conf = await screen.findByTestId('wg-config');
		const priv = /PrivateKey = (\S+)/.exec(conf.textContent ?? '')![1];
		expect(priv).toMatch(/^[A-Za-z0-9+/]{43}=$/);
		expect(sentKey).toMatch(/^[A-Za-z0-9+/]{43}=$/);
		for (const c of calls) expect(c.body).not.toContain(priv);
		expect(screen.getByRole('button', { name: t('rute.preuzmi') })).toBeInTheDocument();
		expect(screen.getByText(t('rute.jednom'))).toBeInTheDocument();
	});

	it('409 pri spremanju peera: pregled se učita ponovno, obrazac ostaje, a ponovni pokušaj šalje isti ključ', async () => {
		const keys: string[] = [];
		let routesGets = 0;
		const calls = stub((method, url, body) => {
			if (method === 'GET' && url === '/api/routes') {
				routesGets++;
				return json({ ...overview, head: routesGets > 1 ? 'h2' : 'h1' });
			}
			if (method === 'PUT' && url === '/api/wg/external/nas') {
				keys.push(JSON.parse(body).publicKey);
				if (keys.length === 1) return json({ error: 'HEAD se pomaknuo', currentHead: 'h2' }, 409);
				return json(peerSaved(keys[keys.length - 1]));
			}
		});
		render(Page);
		await screen.findByText('vps.test.local');
		await fireEvent.click(screen.getByRole('button', { name: t('rute.noviPeer') }));
		await fireEvent.input(screen.getByLabelText(t('rute.imePeera')), { target: { value: 'nas' } });
		await fireEvent.input(screen.getByLabelText(label('rute.podmreze')), { target: { value: '192.168.7.0/24' } });
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiPeer') }));
		await waitFor(() => expect(routesGets).toBe(2));
		expect((screen.getByLabelText(t('rute.imePeera')) as HTMLInputElement).value).toBe('nas');
		expect(await screen.findByText(/HEAD se pomaknuo/)).toBeInTheDocument();
		await waitFor(() => expect(screen.getByRole('button', { name: t('rute.spremiPeer') })).not.toBeDisabled());

		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiPeer') }));
		await screen.findByTestId('wg-config');
		expect(keys).toHaveLength(2);
		expect(keys[1]).toBe(keys[0]);
		expect(JSON.parse(calls.filter((c) => c.method === 'PUT')[1].body).expectedHead).toBe('h2');
	});

	it('409 pri spremanju rute: obrazac ostaje s unosom i novim HEAD-om', async () => {
		let routesGets = 0;
		const calls = stub((method, url) => {
			if (method === 'GET' && url === '/api/routes') {
				routesGets++;
				return json({ ...overview, head: routesGets > 1 ? 'h2' : 'h1' });
			}
			if (method === 'PUT' && url === '/api/routes/novi') {
				return calls.filter((c) => c.method === 'PUT').length === 1
					? json({ error: 'HEAD se pomaknuo', currentHead: 'h2' }, 409)
					: json({ commit: 'c9', applied: true, applyError: null, warnings: [] });
			}
		});
		render(Page);
		await screen.findByText('vps.test.local');
		await fireEvent.click(screen.getByRole('button', { name: t('rute.novaRuta') }));
		await fireEvent.input(screen.getByLabelText(t('rute.ime')), { target: { value: 'novi' } });
		await fireEvent.input(screen.getByLabelText(label('rute.domena')), { target: { value: 'novi.test.local' } });
		await fireEvent.input(screen.getByLabelText(label('rute.upstream')), { target: { value: 'http://198.51.100.9' } });
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiRutu') }));
		await waitFor(() => expect(routesGets).toBe(2));
		expect((screen.getByLabelText(label('rute.domena')) as HTMLInputElement).value).toBe('novi.test.local');
		await waitFor(() => expect(screen.getByRole('button', { name: t('rute.spremiRutu') })).not.toBeDisabled());
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiRutu') }));
		await waitFor(() => expect(calls.filter((c) => c.method === 'PUT')).toHaveLength(2));
		expect(JSON.parse(calls.filter((c) => c.method === 'PUT')[1].body).expectedHead).toBe('h2');
	});

	it('izmjena peera: keepalive kao broj, postojeći ključ, bez konfiguracije', async () => {
		const calls = stub((method, url) => {
			if (method === 'GET' && url === '/api/routes') return json(overview);
			if (method === 'PUT' && url === '/api/wg/external/kamera')
				return json({ ...peerSaved('K'.repeat(43) + '='), peer: { ...peerSaved('').peer, name: 'kamera' } });
		});
		render(Page);
		await screen.findByText('vps.test.local');
		const row = screen.getByText('kamera').closest('tr')!;
		await fireEvent.click(within(row).getByRole('button', { name: t('rute.uredi') }));
		const ka = screen.getByLabelText(t('rute.keepalive'));
		await fireEvent.input(ka, { target: { value: '30' } });
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiPeer') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		expect(JSON.parse(calls.find((c) => c.method === 'PUT')!.body)).toEqual({
			publicKey: 'K'.repeat(43) + '=',
			subnets: [],
			endpoint: null,
			keepalive: 30,
			allowPublic: false,
			expectedHead: 'h1'
		});
		expect(screen.queryByTestId('wg-config')).toBeNull();
		expect(screen.queryByRole('alert')).toBeNull();
	});

	it('keepalive koji nije broj je greška unosa, ne NaN ni null', async () => {
		expect(keepaliveValue('25')).toBe(25);
		expect(keepaliveValue(25)).toBe(25);
		expect(keepaliveValue('')).toBeNull();
		expect(keepaliveValue(null)).toBeNull();
		expect(() => keepaliveValue('abc')).toThrow(t('rute.keepaliveNeispravan'));
		expect(() => keepaliveValue('2.5')).toThrow(t('rute.keepaliveNeispravan'));
		expect(() => keepaliveValue(Number.NaN)).toThrow(t('rute.keepaliveNeispravan'));

		const calls = stub((method, url) => (method === 'GET' && url === '/api/routes' ? json(overview) : undefined));
		render(Page);
		await screen.findByText('vps.test.local');
		const row = screen.getByText('kamera').closest('tr')!;
		await fireEvent.click(within(row).getByRole('button', { name: t('rute.uredi') }));
		// polje je tekst: „abc“ stiže do provjere (number polje bi ga tiho pretvorilo u prazno)
		await fireEvent.input(screen.getByLabelText(t('rute.keepalive')), { target: { value: 'abc' } });
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiPeer') }));
		await waitFor(() => expect(document.body.textContent).toContain(t('rute.keepaliveNeispravan')));
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
	});

	it('IPv6 adresa edgea u Endpointu ide u uglate zagrade', () => {
		const c = deviceConfig({
			privateKey: 'P'.repeat(43) + '=',
			ip: '10.10.0.7',
			edgePublicKey: EDGE_PUB,
			edgeEndpoint: '2001:db8::1',
			edgeIp: '10.10.0.1'
		});
		expect(c).toContain('Endpoint = [2001:db8::1]:51820\n');
	});

	it('L4 ruta: novi port traži potvrdu rekreacije Caddyja, zahtjev nosi vrstu, port, TLS i SNI', async () => {
		const ov = {
			...overview,
			l4: [{ key: '636/tcp', owner: 'route:ldaps', tls: 'terminate', sni: 'ldap.test.local' }],
			caddyImage: { current: 'spaas/caddy:0.5.0', wanted: 'spaas/caddy:0.5.0', upToDate: true },
			edgeFirewallPolicy: 'deferred'
		};
		const calls = stub((method, url) => {
			if (method === 'GET' && url === '/api/routes') return json(ov);
			if (method === 'PUT') return json({ commit: 'c3', applied: true, applyError: null, warnings: ['W1'] });
		});
		render(Page);
		await screen.findByText('vps.test.local');
		expect(screen.getByTestId('l4-firewall-deferred')).toBeInTheDocument();
		expect(screen.queryByTestId('caddy-outdated')).toBeNull();
		expect(screen.getByText(t('l4.prazno'))).toBeInTheDocument();

		await fireEvent.click(screen.getByRole('button', { name: t('l4.nova') }));
		await fireEvent.input(screen.getByLabelText(t('rute.ime')), { target: { value: 'git-ssh' } });
		await fireEvent.input(screen.getByLabelText(label('l4.port')), { target: { value: '443' } });
		expect(screen.getByText(t('l4.portRezerviran'))).toBeInTheDocument();
		await fireEvent.input(screen.getByLabelText(label('l4.port')), { target: { value: '2222' } });
		await fireEvent.input(screen.getByLabelText(label('rute.upstream')), { target: { value: '192.168.1.5:22' } });
		await fireEvent.click(screen.getByRole('button', { name: t('rute.spremiRutu') }));

		const dialog = await screen.findByRole('alertdialog');
		expect(within(dialog).getByText(t('l4.potvrdaRekreacije', { promjena: '+2222/tcp' }))).toBeInTheDocument();
		expect(calls.some((c) => c.method === 'PUT')).toBe(false);
		await fireEvent.click(within(dialog).getByRole('button', { name: t('l4.potvrdaDa') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT' && c.url === '/api/routes/git-ssh')).toBe(true));
		expect(JSON.parse(calls.find((c) => c.method === 'PUT')!.body)).toMatchObject({
			domain: null,
			upstream: '192.168.1.5:22',
			kind: 'tcp',
			listen: 2222,
			tls: 'none',
			sni: null,
			expectedHead: 'h1'
		});
		expect(await screen.findByText(/W1/)).toBeInTheDocument();
	});

	it('nepročitan image Caddyja (edge nedostupan) ne nudi nadogradnju', async () => {
		stub((method, url) =>
			method === 'GET' && url === '/api/routes'
				? json({ ...overview, l4: [], caddyImage: { current: null, wanted: 'spaas/caddy:0.5.0', upToDate: false } })
				: undefined
		);
		render(Page);
		await screen.findByText('vps.test.local');
		expect(screen.queryByTestId('caddy-outdated')).toBeNull();
	});

	it('stari Caddy bez L4 modula: nadogradnja uz potvrdu pokreće posao', async () => {
		const calls = stub((method, url) => {
			if (method === 'GET' && url === '/api/routes') {
				return json({ ...overview, l4: [], caddyImage: { current: 'spaas/caddy', wanted: 'spaas/caddy:0.5.0', upToDate: false } });
			}
			if (method === 'POST' && url === '/api/routes/caddy-image') return json({ jobId: 'job12345678' });
		});
		render(Page);
		const banner = await screen.findByTestId('caddy-outdated');
		await fireEvent.click(within(banner).getByRole('button', { name: t('l4.nadogradi') }));
		expect(calls.some((c) => c.method === 'POST')).toBe(false);
		const dialog = await screen.findByRole('alertdialog');
		await fireEvent.click(within(dialog).getByRole('button', { name: t('l4.nadogradi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.url === '/api/routes/caddy-image')).toBe(true));
	});

	it('image s L4 modulom koji nije očekivani: samo napomena, bez nadogradnje; izostavljeni L4 servisi su popisani', async () => {
		stub((method, url) =>
			method === 'GET' && url === '/api/routes'
				? json({
						...overview,
						l4: [],
						caddyImage: { current: 'spaas/caddy:0.6.0', wanted: 'spaas/caddy:0.5.0', upToDate: false, l4: true },
						l4Excluded: { ldap: 'port 636/tcp je zauzet na edgeu' }
					})
				: undefined
		);
		render(Page);
		await screen.findByText('vps.test.local');
		expect(screen.queryByTestId('caddy-outdated')).toBeNull();
		expect(screen.getByTestId('caddy-other-image')).toBeInTheDocument();
		const ex = screen.getByTestId('l4-excluded');
		expect(within(ex).getByRole('link', { name: 'ldap' })).toHaveAttribute('href', '/services/ldap');
		expect(ex.textContent).toContain('port 636/tcp je zauzet na edgeu');
	});

	it('preskakanje provjere TLS-a samo za https, uz upozorenje', async () => {
		stub((method, url) => (method === 'GET' && url === '/api/routes' ? json(overview) : undefined));
		render(Page);
		await screen.findByText('vps.test.local');
		await fireEvent.click(screen.getByRole('button', { name: t('rute.novaRuta') }));
		await fireEvent.input(screen.getByLabelText(label('rute.upstream')), { target: { value: 'http://198.51.100.7' } });
		expect(screen.queryByLabelText(t('rute.tlsSkip'))).toBeNull();
		await fireEvent.input(screen.getByLabelText(label('rute.upstream')), { target: { value: 'https://198.51.100.7' } });
		await fireEvent.click(screen.getByLabelText(t('rute.tlsSkip')));
		expect(screen.getByText(t('rute.tlsSkipUpozorenje'))).toBeInTheDocument();
	});
});
