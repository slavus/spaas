import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';

vi.mock('$app/navigation', () => ({ goto: vi.fn() }));

const { default: ServiceLogs } = await import('./ServiceLogs.svelte');

/**
 * Lažni tok (SSE preko fetcha): svaki zahtjev na `/logs/stream` dobiva tijelo koje test puni događajima; bilježi
 * se URL i je li zahtjev prekinut (AbortSignal).
 */
interface Stream {
	url: string;
	signal: AbortSignal;
	send: (e: Record<string, unknown>) => void;
	finish: () => void;
}

let streams: Stream[] = [];
let streamStatus = 200;
let plain: string[] = [];
let plainText = 'app | INFO stari redak\n';

beforeEach(() => {
	streams = [];
	streamStatus = 200;
	plain = [];
	plainText = 'app | INFO stari redak\n';
	vi.stubGlobal(
		'fetch',
		vi.fn(async (url: string, init: RequestInit) => {
			if (url.includes('/logs/stream')) {
				if (streamStatus !== 200) {
					return new Response(JSON.stringify({ code: streamStatus === 429 ? 'LOG_STREAMS_LIMIT' : 'X', error: 'greška' }), {
						status: streamStatus
					});
				}
				let ctrl!: ReadableStreamDefaultController<Uint8Array>;
				const body = new ReadableStream<Uint8Array>({ start: (c) => (ctrl = c) });
				const enc = new TextEncoder();
				const signal = init.signal as AbortSignal;
				signal.addEventListener('abort', () => {
					try {
						ctrl.error(new DOMException('aborted', 'AbortError'));
					} catch {
						// već zatvoren
					}
				});
				streams.push({
					url,
					signal,
					send: (e) => ctrl.enqueue(enc.encode(`data:${JSON.stringify(e)}\n\n`)),
					finish: () => ctrl.close()
				});
				return new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
			}
			plain.push(url);
			return new Response(JSON.stringify({ text: plainText }), { status: 200 });
		})
	);
});

afterEach(() => vi.unstubAllGlobals());

const props = { service: 'demo', containers: ['app', 'db'], node: 'n1', composePath: '/services/demo/compose.yml' };
const line = (text: string, c = 'app') => ({ type: 'line', c, ts: '2026-11-11T10:00:00.123Z', text });
const box = () => screen.getByTestId('logbox');

describe('logovi uživo', () => {
	it('followAppendsLines: „prati“ otvara tok i dodaje retke kao tekst', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		expect(streams[0].url).toBe('/api/services/demo/logs/stream?container=&tail=200');
		streams[0].send(line('INFO pokrenut'));
		streams[0].send(line('ERROR <b>pukao</b> \u001b[31mcrveno\u001b[0m', 'db'));
		await waitFor(() => expect(box()).toHaveTextContent('<b>pukao</b> crveno'));
		// HTML iz retka je tekst, ne element; ANSI je uklonjen
		expect(box().querySelector('b')).toBeNull();
		const err = box().querySelector('.e');
		expect(err).toHaveTextContent('ERROR <b>pukao</b> crveno');
		expect(box().querySelectorAll('.sv')[1]).toHaveTextContent('db');
		expect(screen.getByText(/isto kao: ssh n1 docker compose -f \/services\/demo\/compose.yml logs -f/)).toBeInTheDocument();
	});

	it('filter odmah lokalno, a kontroleru (q) nakon 600 ms bez tipkanja', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		streams[0].send(line('INFO prvi'));
		streams[0].send(line('WARN drugi'));
		await waitFor(() => expect(box()).toHaveTextContent('drugi'));
		await fireEvent.input(screen.getByPlaceholderText(t('logovi.filtriraj')), { target: { value: 'DRUGI' } });
		await waitFor(() => expect(box()).not.toHaveTextContent('prvi'));
		expect(box()).toHaveTextContent('drugi');
		// lokalni filter bez ponovnog spajanja; filter kontroleru tek nakon pauze u tipkanju
		expect(streams).toHaveLength(1);
		await waitFor(() => expect(streams).toHaveLength(2), { timeout: 2000 });
		expect(streams[0].signal.aborted).toBe(true);
		expect(streams[1].url).toBe('/api/services/demo/logs/stream?container=&tail=200&q=DRUGI');
	});

	it('Enter šalje filter kontroleru odmah', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		const q = screen.getByPlaceholderText(t('logovi.filtriraj'));
		await fireEvent.input(q, { target: { value: 'greška x' } });
		await fireEvent.keyDown(q, { key: 'Enter' });
		await waitFor(() => expect(streams).toHaveLength(2), { timeout: 300 });
		expect(streams[1].url).toContain('&q=gre%C5%A1ka%20x');
	});

	it('401 pri otvaranju vodi na prijavu', async () => {
		streamStatus = 401;
		const { goto } = await import('$app/navigation');
		render(ServiceLogs, props);
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/login'));
	});

	it('skrivena kartica dulje od 5 min zatvara tok i nudi „nastavi“', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		vi.useFakeTimers();
		let hidden = true;
		Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
		try {
			document.dispatchEvent(new Event('visibilitychange'));
			await vi.advanceTimersByTimeAsync(5 * 60_000 + 10);
			expect(streams[0].signal.aborted).toBe(true);
		} finally {
			hidden = false;
			vi.useRealTimers();
		}
		expect(await screen.findByText(t('logovi.skriveno'))).toBeInTheDocument();
		await fireEvent.click(screen.getByRole('button', { name: t('logovi.nastavi') }));
		await waitFor(() => expect(streams).toHaveLength(2));
	});

	it('bez „prati“: filter kontejnera je točan (app ne uključuje app2)', async () => {
		// docker compose logs: prefiks je <kontejner>-<broj>
		plainText = 'app-1  | INFO iz app\napp2-1  | INFO iz app2\n';
		render(ServiceLogs, { ...props, containers: ['app', 'app2'] });
		await waitFor(() => expect(streams).toHaveLength(1));
		await fireEvent.click(screen.getByLabelText(t('logovi.prati')));
		await waitFor(() => expect(box()).toHaveTextContent('iz app2'));
		await fireEvent.change(screen.getByLabelText(t('logovi.kontejner')), { target: { value: 'app' } });
		// drugo čitanje (s kontejnerom) mora završiti prije provjere
		await waitFor(() => expect(plain).toHaveLength(2));
		await waitFor(() => expect(box()).not.toHaveTextContent('iz app2'));
		expect(box()).toHaveTextContent('iz app');
	});

	it('endForbiddenShowsMessageAndCloses', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		streams[0].send({ type: 'end', reason: 'forbidden' });
		expect(await screen.findByText(t('logovi.kraj.forbidden'))).toBeInTheDocument();
		await waitFor(() => expect(streams[0].signal.aborted).toBe(true));
		expect(screen.queryByRole('button', { name: t('logovi.nastavi') })).toBeNull();
	});

	it('timeout nudi „nastavi“ koji otvara novi tok', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		streams[0].send({ type: 'end', reason: 'timeout' });
		await fireEvent.click(await screen.findByRole('button', { name: t('logovi.nastavi') }));
		await waitFor(() => expect(streams).toHaveLength(2));
	});

	it('429 pri otvaranju: previše otvorenih praćenja', async () => {
		streamStatus = 429;
		render(ServiceLogs, props);
		expect(await screen.findByText(t('logovi.previse'))).toBeInTheDocument();
	});

	it('containerChangeReconnects: drugi kontejner zatvara stari tok i otvara novi', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		await fireEvent.change(screen.getByLabelText(t('logovi.kontejner')), { target: { value: 'db' } });
		await waitFor(() => expect(streams).toHaveLength(2));
		expect(streams[0].signal.aborted).toBe(true);
		expect(streams[1].url).toBe('/api/services/demo/logs/stream?container=db&tail=200');
	});

	it('gapLine: preskočeni retci', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		streams[0].send({ type: 'gap', dropped: 42 });
		expect(await screen.findByText(t('logovi.preskoceno', { n: 42 }))).toBeInTheDocument();
	});

	it('unmountCloses', async () => {
		const { unmount } = render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		unmount();
		expect(streams[0].signal.aborted).toBe(true);
	});

	it('bez „prati“: dosadašnji GET i osvježavanje na zahtjev, tok zatvoren', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		await fireEvent.click(screen.getByLabelText(t('logovi.prati')));
		await waitFor(() => expect(plain).toContain('/api/services/demo/logs?tail=200'));
		expect(streams[0].signal.aborted).toBe(true);
		await waitFor(() => expect(box()).toHaveTextContent('stari redak'));
		await fireEvent.click(screen.getByRole('button', { name: t('preuzet.logOsvjezi') }));
		await waitFor(() => expect(plain.filter((u) => u.includes('/logs?'))).toHaveLength(2));
	});

	it('filter upisan bez „prati“ ide kontroleru kad se praćenje uključi (i obrisan ne ostaje)', async () => {
		render(ServiceLogs, props);
		await waitFor(() => expect(streams).toHaveLength(1));
		const q = screen.getByPlaceholderText(t('logovi.filtriraj'));
		expect(q).toHaveAttribute('maxlength', '200');
		const prati = screen.getByLabelText(t('logovi.prati'));
		await fireEvent.click(prati);
		await fireEvent.input(q, { target: { value: 'x' } });
		await new Promise((r) => setTimeout(r, 700));
		await fireEvent.click(prati);
		await waitFor(() => expect(streams).toHaveLength(2));
		expect(streams[1].url).toContain('&q=x');
		await fireEvent.click(prati);
		await fireEvent.input(q, { target: { value: '' } });
		await new Promise((r) => setTimeout(r, 700));
		await fireEvent.click(prati);
		await waitFor(() => expect(streams).toHaveLength(3));
		expect(streams[2].url).not.toContain('&q=');
	});
});
