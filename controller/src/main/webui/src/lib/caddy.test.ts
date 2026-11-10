import { afterEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import type { CaddyBlock, CaddyManual } from '#lib/api.ts';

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
	return undefined;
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
		expect(put.body).toEqual({ text: 'php.example.org {\n\trespond ok\n}\n', expectedHead: HEAD });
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
			acceptDropped: true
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
});
