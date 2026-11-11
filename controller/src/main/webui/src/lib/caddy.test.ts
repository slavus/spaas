import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { CaddyBlock, CaddyManual, Drift } from '#lib/api.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));
vi.mock('$app/state', () => ({ page: { url: new URL('http://localhost/settings/caddy'), params: {} } }));

const { blockTitle, conversions, kindLabel, routeName, savedMessage } = await import('./caddy');
const { default: Page } = await import('../routes/settings/caddy/+page.svelte');

const HEAD = 'a'.repeat(40);

function block(over: Partial<CaddyBlock>): CaddyBlock {
	return {
		index: 0,
		kind: 'SITE',
		addresses: [],
		text: '',
		startLine: 1,
		endLine: 1,
		conversion: { ok: false, reason: null, domain: null, upstream: null, dropped: [], services: [] },
		sha256: `sha-${over.index ?? 0}-${(over.text ?? '').length}`,
		...over
	};
}

const MANUAL: CaddyManual = {
	head: HEAD,
	text: '# stari\nstari.example.org {\n\treverse_proxy 192.168.1.5:80\n}\n',
	parseError: null,
	generatedPreview: '# spaas: generirano\n',
	confFiles: ['sites/extra.caddy'],
	lineOffset: 30,
	blocks: [
		block({ index: 0, kind: 'COMMENT', text: '# stari\n' }),
		block({
			index: 1,
			addresses: ['stari.example.org'],
			text: 'stari.example.org {\n\treverse_proxy 192.168.1.5:80\n}\n',
			startLine: 2,
			endLine: 4,
			conversion: {
				ok: true,
				reason: null,
				domain: 'stari.example.org',
				upstream: '192.168.1.5:80',
				dropped: ['encode gzip'],
				services: []
			}
		}),
		block({
			index: 2,
			addresses: ['php.example.org'],
			text: 'php.example.org {\n\tphp_fastcgi php:9000\n}\n',
			startLine: 6,
			endLine: 8,
			conversion: {
				ok: false,
				reason: 'Složen blok (php_fastcgi)',
				domain: null,
				upstream: null,
				dropped: [],
				services: []
			}
		})
	]
};

type Call = { method: string; url: string; body: unknown };

function stub(route: (method: string, url: string) => Response | undefined): Call[] {
	const calls: Call[] = [];
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init?: RequestInit) => {
			const method = init?.method ?? 'GET';
			calls.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : undefined });
			return route(method, url) ?? new Response(JSON.stringify({}), { status: 200 });
		})
	);
	return calls;
}

const json = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

function api(method: string, url: string): Response | undefined {
	if (method === 'GET' && url === '/api/caddy/manual') return json(MANUAL);
	if (method === 'GET' && url.startsWith('/api/history')) return json({ commits: [], running: [] });
	if (method === 'GET' && url === '/api/drift') return json([]);
	return undefined;
}

const CADDY_DRIFT: Drift = {
	kind: 'caddy',
	subject: 'edge',
	node: 'edge',
	detectedAt: '2026-11-11T10:00:00Z',
	diff: '=== Caddyfile ===\n+novi.example.org {\n=== conf/sites/extra.caddy ===\n-a\n+b\n',
	files: ['Caddyfile', 'conf/sites/extra.caddy'],
	acceptBlocked: null
};

/** stranica s driftom Caddyja; ostali zahtjevi kao {@link api} */
function withDrift(d: Drift, after: () => boolean) {
	return (m: string, u: string) =>
		m === 'GET' && u === '/api/drift' ? json(after() ? [] : [d]) : api(m, u);
}

afterEach(() => {
	vi.unstubAllGlobals();
});

describe('caddy helpers', () => {
	it('labels kinds and titles blocks', () => {
		expect(kindLabel('SNIPPET')).toBe('snippet');
		expect(blockTitle(block({ addresses: ['a.hr', 'b.hr'] }))).toBe('a.hr, b.hr');
		expect(blockTitle(block({ kind: 'IMPORT', text: 'import sites/*\n' }))).toBe('import sites/*');
	});

	it('suggests a route name from the domain', () => {
		expect(routeName('Stari.Example.org')).toBe('stari');
		expect(routeName('my_app.example.org')).toBe('my-app');
		expect(routeName('x.example.org')).toBe('');
		expect(routeName(null)).toBe('');
	});

	it('describes save outcome', () => {
		expect(savedMessage({ commit: null, applied: false, applyError: null })).toBe(t('caddy.bezPromjene'));
		expect(savedMessage({ commit: 'abcdef1234', applied: true, applyError: null })).toContain('abcdef1');
		expect(savedMessage({ commit: 'abcdef1234', applied: false, applyError: 'Caddy pao' })).toContain('Caddy pao');
	});

	it('offers bind only when a service matches', () => {
		const ok = MANUAL.blocks[1];
		expect(conversions(ok)).toEqual({ route: true, service: false });
		expect(conversions({ ...ok, conversion: { ...ok.conversion, services: ['beta'] } })).toEqual({
			route: true,
			service: true
		});
		expect(conversions(MANUAL.blocks[2])).toEqual({ route: false, service: false });
	});
});

describe('Postavke → Caddy', () => {
	it('lists blocks with kinds, says the part is manual and explains complex blocks', async () => {
		stub(api);
		render(Page);
		await screen.findByText('stari.example.org');
		expect(screen.getByRole('note').textContent).toContain('spaas ga ne dira');
		expect(screen.getAllByText(t('caddy.vrsta.SITE'))).toHaveLength(2);
		expect(screen.getByText(t('caddy.vrsta.COMMENT'))).toBeTruthy();
		expect(screen.getAllByRole('button', { name: t('caddy.pretvoriURutu') })).toHaveLength(1);
		expect(screen.queryByRole('button', { name: t('caddy.veziNaServis') })).toBeNull();
		expect(screen.getByText(t('caddy.nePretvara', { razlog: 'Složen blok (php_fastcgi)' }))).toBeTruthy();
		expect(screen.getByText('caddy/conf/sites/extra.caddy')).toBeTruthy();
	});

	it('edits one block with expectedHead', async () => {
		const calls = stub((m, u) => {
			if (m === 'PUT') return json({ commit: 'b'.repeat(40), applied: true, applyError: null, warnings: [] });
			return api(m, u);
		});
		render(Page);
		await screen.findByText('php.example.org');
		await fireEvent.click(screen.getAllByRole('button', { name: t('caddy.uredi') })[2]);
		const area = screen.getByRole('textbox', { name: 'php.example.org' });
		await fireEvent.input(area, { target: { value: 'php.example.org {\n\trespond ok\n}\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'PUT')).toBe(true));
		const put = calls.find((c) => c.method === 'PUT')!;
		expect(put.url).toBe('/api/caddy/manual/blocks/2');
		expect(put.body).toEqual({
			text: 'php.example.org {\n\trespond ok\n}\n',
			expectedHead: HEAD,
			expectedBlock: MANUAL.blocks[2].sha256
		});
		await screen.findByText(t('caddy.spremljeno', { commit: 'bbbbbbb' }));
	});

	it('converts a simple block into a route and shows dropped lines', async () => {
		const calls = stub((m, u) => {
			if (m === 'POST') return json({ commit: 'c'.repeat(40), applied: true, applyError: null, warnings: [] });
			return api(m, u);
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('caddy.pretvoriURutu') }));
		expect(screen.getByText(t('caddy.gubiSe', { linije: 'encode gzip' }))).toBeTruthy();
		expect((screen.getByRole('textbox', { name: t('caddy.imeRute') }) as HTMLInputElement).value).toBe('stari');
		await fireEvent.click(screen.getByRole('checkbox'));
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.pretvori') }));
		await waitFor(() => expect(calls.some((c) => c.method === 'POST')).toBe(true));
		const post = calls.find((c) => c.method === 'POST')!;
		expect(post.url).toBe('/api/caddy/manual/blocks/1/convert');
		expect(post.body).toEqual({
			to: 'route',
			name: 'stari',
			service: null,
			via: 'direct',
			allowPrivate: true,
			expectedHead: HEAD,
			acceptDropped: true,
			expectedBlock: MANUAL.blocks[1].sha256
		});
	});

	it('shows why the edge could not validate (503) instead of a Caddy rejection', async () => {
		stub((m, u) => {
			if (m === 'PUT')
				return json(
					{ code: 'CADDY_VALIDATE_UNAVAILABLE', error: 'Caddyfile se ne može provjeriti na edge: is not running' },
					503
				);
			return api(m, u);
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('caddy.urediCijeli') }));
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		const alert = (await screen.findByRole('alert')).textContent ?? '';
		expect(alert).toContain('is not running');
		expect(alert).not.toContain('odbija');
	});

	it('shows Caddy message when the edge rejects the manual part', async () => {
		stub((m, u) => {
			if (m === 'PUT')
				return json(
					{
						violations: [
							{ code: 'CADDYFILE_INVALID', message: 'Caddy odbija konfiguraciju: Caddyfile:33 (ručni dio, linija 3)' }
						]
					},
					422
				);
			return api(m, u);
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('caddy.urediCijeli') }));
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		expect((await screen.findByRole('alert')).textContent).toContain('ručni dio, linija 3');
	});

	/** 409 pa ponovno učitavanje: drugi blok na istom indeksu zatvara uređivanje (ne prepisuje se) */
	it('closes block editing after a conflict when the block at that index changed', async () => {
		const moved: CaddyManual = {
			...MANUAL,
			head: 'd'.repeat(40),
			blocks: [MANUAL.blocks[0], MANUAL.blocks[1], block({ index: 2, text: 'novi.example.org {\n}\n', addresses: ['novi.example.org'] })]
		};
		let reloaded = false;
		const calls = stub((m, u) => {
			if (m === 'PUT') {
				reloaded = true;
				return json({ error: 'HEAD se pomaknuo', currentHead: 'd'.repeat(40) }, 409);
			}
			if (m === 'GET' && u === '/api/caddy/manual' && reloaded) return json(moved);
			return api(m, u);
		});
		render(Page);
		await screen.findByText('php.example.org');
		await fireEvent.click(screen.getAllByRole('button', { name: t('caddy.uredi') })[2]);
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		expect((await screen.findByRole('alert')).textContent).toContain(t('caddy.blokPromijenjen', { broj: 3 }));
		expect(screen.queryByRole('textbox', { name: 'php.example.org' })).toBeNull();
		expect(calls.filter((c) => c.method === 'PUT')).toHaveLength(1);
	});

	it('keeps block editing after a conflict when the block is unchanged and sends the new head', async () => {
		const newer: CaddyManual = { ...MANUAL, head: 'e'.repeat(40) };
		let puts = 0;
		const calls = stub((m, u) => {
			if (m === 'PUT') {
				puts++;
				if (puts === 1) return json({ error: 'HEAD se pomaknuo', currentHead: newer.head }, 409);
				return json({ commit: 'f'.repeat(40), applied: true, applyError: null, warnings: [] });
			}
			if (m === 'GET' && u === '/api/caddy/manual' && puts > 0) return json(newer);
			return api(m, u);
		});
		render(Page);
		await screen.findByText('php.example.org');
		await fireEvent.click(screen.getAllByRole('button', { name: t('caddy.uredi') })[2]);
		const area = screen.getByRole('textbox', { name: 'php.example.org' });
		await fireEvent.input(area, { target: { value: 'php.example.org {\n\trespond ok\n}\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		expect((await screen.findByRole('alert')).textContent).toContain(t('caddy.blokIsti'));
		const kept = screen.getByRole('textbox', { name: 'php.example.org' }) as HTMLTextAreaElement;
		expect(kept.value).toBe('php.example.org {\n\trespond ok\n}\n');
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		await waitFor(() => expect(puts).toBe(2));
		expect(calls.filter((c) => c.method === 'PUT')[1].body).toMatchObject({ expectedHead: newer.head });
	});

	it('closes conversion after BLOCK_CHANGED', async () => {
		const moved: CaddyManual = {
			...MANUAL,
			blocks: [MANUAL.blocks[0], { ...MANUAL.blocks[1], text: 'stari.example.org {\n\trespond x\n}\n' }, MANUAL.blocks[2]]
		};
		let posted = false;
		stub((m, u) => {
			if (m === 'POST') {
				posted = true;
				return json({ code: 'BLOCK_CHANGED', error: 'Ručni blok 2 se promijenio' }, 409);
			}
			if (m === 'GET' && u === '/api/caddy/manual' && posted) return json(moved);
			return api(m, u);
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('caddy.pretvoriURutu') }));
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.pretvori') }));
		expect((await screen.findByRole('alert')).textContent).toContain(t('caddy.blokPromijenjen', { broj: 2 }));
		expect(screen.queryByRole('button', { name: t('caddy.pretvori') })).toBeNull();
	});

	it('keeps the whole-manual draft after a conflict but asks for explicit confirmation', async () => {
		const newer: CaddyManual = { ...MANUAL, head: 'e'.repeat(40), text: MANUAL.text + '# tuđe\n' };
		let puts = 0;
		const calls = stub((m, u) => {
			if (m === 'PUT') {
				puts++;
				if (puts === 1) return json({ error: 'HEAD se pomaknuo', currentHead: newer.head }, 409);
				return json({ commit: 'f'.repeat(40), applied: true, applyError: null, warnings: [] });
			}
			if (m === 'GET' && u === '/api/caddy/manual' && puts > 0) return json(newer);
			return api(m, u);
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('caddy.urediCijeli') }));
		const area = screen.getByRole('textbox', { name: t('caddy.cijeli') });
		await fireEvent.input(area, { target: { value: 'moje\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		expect((await screen.findByRole('alert')).textContent).toContain(t('caddy.zastarjelo'));
		expect((screen.getByRole('textbox', { name: t('caddy.cijeli') }) as HTMLTextAreaElement).value).toBe('moje\n');
		expect(screen.queryByRole('button', { name: t('caddy.spremi') })).toBeNull();
		expect(puts).toBe(1);

		// odbacivanje učitava tuđu verziju
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.ucitajNovu') }));
		expect((screen.getByRole('textbox', { name: t('caddy.cijeli') }) as HTMLTextAreaElement).value).toBe(newer.text);
		await fireEvent.input(screen.getByRole('textbox', { name: t('caddy.cijeli') }), { target: { value: 'moje\n' } });
		await fireEvent.click(screen.getByRole('button', { name: t('caddy.spremi') }));
		await waitFor(() => expect(puts).toBe(2));
		expect(calls.filter((c) => c.method === 'PUT')[1].body).toEqual({ text: 'moje\n', expectedHead: newer.head });
	});

	it('caddyDriftBannerAcceptsManualPart', async () => {
		let accepted = false;
		const calls = stub((m, u) => {
			if (m === 'POST' && u === '/api/drift/caddy/edge/accept') {
				accepted = true;
				return json({ commit: 'c'.repeat(40) });
			}
			return withDrift(CADDY_DRIFT, () => accepted)(m, u);
		});
		render(Page);
		// naslov bannera i naslov diffa
		expect(await screen.findAllByText(t('driftBanner.caddyNaslov', { edge: 'edge' }))).toHaveLength(2);
		expect(screen.getByText(t('driftBanner.caddyOpis'))).toBeTruthy();
		// samo conf datoteka: Caddyfile ostaje iz gita
		await fireEvent.click(screen.getByRole('checkbox', { name: 'Caddyfile' }));
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.caddyPrihvati') }));
		await waitFor(() => expect(accepted).toBe(true));
		expect(calls.find((c) => c.url === '/api/drift/caddy/edge/accept')?.body).toEqual({
			files: ['conf/sites/extra.caddy'],
			revertUnapplied: false
		});
		expect((await screen.findByRole('status')).textContent).toBe(
			`${t('caddy.driftRijesen')} ${t('povijest.prihvaceno', { commit: 'ccccccc' })}`
		);
		await waitFor(() =>
			expect(screen.queryAllByText(t('driftBanner.caddyNaslov', { edge: 'edge' }))).toHaveLength(0)
		);
	});

	it('caddySecretFileCannotBeSelected', async () => {
		let accepted = false;
		const withKey = {
			...CADDY_DRIFT,
			files: ['Caddyfile', 'conf/sites/extra.caddy', 'conf/tls/site.key'],
			blocked: { 'conf/tls/site.key': 'sadrži privatni ključ (PEM); ne ide u git' }
		};
		const calls = stub((m, u) => {
			if (m === 'POST' && u === '/api/drift/caddy/edge/accept') {
				accepted = true;
				return json({ commit: 'c'.repeat(40) });
			}
			return withDrift(withKey, () => accepted)(m, u);
		});
		render(Page);
		const key = (await screen.findByRole('checkbox', { name: /conf\/tls\/site\.key/ })) as HTMLInputElement;
		expect(key.disabled && !key.checked).toBe(true);
		expect(screen.getByText('(sadrži privatni ključ (PEM); ne ide u git)')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.caddyPrihvati') }));
		await waitFor(() => expect(accepted).toBe(true));
		expect(calls.find((c) => c.url === '/api/drift/caddy/edge/accept')?.body).toEqual({
			files: ['Caddyfile', 'conf/sites/extra.caddy'],
			revertUnapplied: false
		});
	});

	it('caddyDriftInGeneratedPartOnlyOverwrites', async () => {
		let overwritten = false;
		const blocked = { ...CADDY_DRIFT, files: ['Caddyfile'], acceptBlocked: 'generirani dio se iscrtava iz app.yml' };
		const calls = stub((m, u) => {
			if (m === 'POST' && u === '/api/drift/caddy/edge/overwrite') {
				overwritten = true;
				return json({});
			}
			return withDrift(blocked, () => overwritten)(m, u);
		});
		render(Page);
		const accept = await screen.findByRole('button', { name: t('driftBanner.caddyPrihvati') });
		expect((accept as HTMLButtonElement).disabled).toBe(true);
		expect(screen.getByText(t('driftBanner.nijeMoguce', { razlog: blocked.acceptBlocked }))).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.pregazi') }));
		expect(screen.getByText(t('driftBanner.caddyPregaziPotvrda', { edge: 'edge' }))).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.pregaziDa') }));
		await waitFor(() => expect(overwritten).toBe(true));
		expect(calls.some((c) => c.url.endsWith('/accept'))).toBe(false);
		expect((await screen.findByRole('status')).textContent).toBe(
			`${t('caddy.driftRijesen')} ${t('driftBanner.caddyPregazeno')}`
		);
	});

	it('caddyAcceptWhilePendingAsksToRevertAndShowsApplyError', async () => {
		let attempts = 0;
		const calls = stub((m, u) => {
			if (m === 'POST' && u === '/api/drift/caddy/edge/accept') {
				attempts++;
				if (attempts === 1) {
					return json(
						{ error: 'x', violations: [{ code: 'CADDY_NOT_APPLIED', field: null, message: 'noviji commit' }] },
						422
					);
				}
				return json({ commit: 'd'.repeat(40), applyError: 'Caddy reload nije uspio' });
			}
			return withDrift(CADDY_DRIFT, () => attempts > 1)(m, u);
		});
		render(Page);
		await fireEvent.click(await screen.findByRole('button', { name: t('driftBanner.caddyPrihvati') }));
		expect(await screen.findByText(t('driftBanner.caddyPonisti', { edge: 'edge' }))).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: t('driftBanner.caddyPonistiDa') }));
		await waitFor(() => expect(attempts).toBe(2));
		expect(calls.filter((c) => c.url.endsWith('/accept'))[1].body).toEqual({
			files: [],
			revertUnapplied: true
		});
		expect((await screen.findByRole('status')).textContent).toContain(
			t('povijest.nijePrimijenjeno', { greska: 'Caddy reload nije uspio' })
		);
	});
});
