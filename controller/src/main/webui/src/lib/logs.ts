/**
 * Logovi servisa: razina retka za boju, filter prikaza, prsten zadnjih redaka i čitanje toka (SSE) s kontrolera.
 * Retci se uvijek prikazuju kao tekst (nikad kao HTML); ANSI nizovi i kontrolni znakovi se uklanjaju.
 */

/** Događaj toka logova (`GET /api/services/{s}/logs/stream`, `LogEvent` na kontroleru). */
export interface LogEvent {
	type: 'line' | 'gap' | 'ping' | 'end';
	/** kontejner (prazno kad redak nema prefiks) */
	c?: string | null;
	/** vrijeme iz `--timestamps` (prazno kad ga nema) */
	ts?: string | null;
	text?: string | null;
	dropped?: number;
	/** `forbidden`, `timeout`, `exited`, `node-unavailable` ili `limit` */
	reason?: string | null;
}

const ERR = /\b(error|err|fatal|crit|critical|panic)\b|exception/i;
const WARN = /\b(warn|warning)\b/i;

/** Razina retka po prvih 200 znakova: `e` greška, `w` upozorenje, `i` ostalo. */
export function level(text: string): 'e' | 'w' | 'i' {
	const head = text.slice(0, 200);
	if (ERR.test(head)) return 'e';
	if (WARN.test(head)) return 'w';
	return 'i';
}

/** Filter prikaza: podniz bez obzira na velika i mala slova; prazan upit propušta sve. */
export function matches(line: string, query: string): boolean {
	if (!query) return true;
	return line.toLowerCase().includes(query.toLowerCase());
}

// CSI (boje, pomak kursora), OSC (naslov prozora) i ostali ESC nizovi, pa kontrolni znakovi osim taba
// eslint-disable-next-line no-control-regex
const ANSI = /\u001b\[[0-?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)|\u001b[@-Z\\-_]|[\u0000-\u0008\u000b-\u001f\u007f]/g;

/** Uklanja ANSI nizove i kontrolne znakove (tab ostaje). */
export function stripAnsi(s: string): string {
	return s.replace(ANSI, '');
}

/** Prsten zadnjih `max` elemenata (zadano 2000 redaka). */
export class Ring<T> {
	private buf: T[] = [];

	constructor(readonly max = 2000) {}

	push(x: T): void {
		this.buf.push(x);
		if (this.buf.length > this.max) this.buf.splice(0, this.buf.length - this.max);
	}

	items(): T[] {
		return [...this.buf];
	}

	clear(): void {
		this.buf = [];
	}

	get size(): number {
		return this.buf.length;
	}
}

/**
 * Okviri SSE-a iz pročitanog teksta: svaki okvir završava praznim retkom, podaci su u retcima `data:`. Vraća
 * pročitane događaje i nedovršeni ostatak (ide ispred sljedećeg dijela).
 */
export function parseSse(text: string): { events: LogEvent[]; rest: string } {
	const events: LogEvent[] = [];
	const frames = text.split(/\r?\n\r?\n/);
	const rest = frames.pop() ?? '';
	for (const f of frames) {
		const data = f
			.split(/\r?\n/)
			.filter((l) => l.startsWith('data:'))
			.map((l) => l.slice(5).replace(/^ /, ''))
			.join('\n');
		if (!data) continue;
		try {
			events.push(JSON.parse(data) as LogEvent);
		} catch {
			// neispravan okvir se preskače
		}
	}
	return { events, rest };
}

/** Bez ijednog dijela toka ovoliko dugo (kontroler pinga svakih 15 s) veza se smatra prekinutom. */
export const STREAM_IDLE_MS = 45_000;

/** Ishod otvaranja toka koji nije uspio (prije prvog događaja). */
export type OpenFailure = { status: number; code: string | null; message: string | null };

export interface StreamHandlers {
	onevent: (e: LogEvent) => void;
	/** otvaranje nije uspjelo (npr. 429 `LOG_STREAMS_LIMIT`, 403) */
	onfail: (f: OpenFailure) => void;
	/** veza je pukla bez događaja `end` (mreža, restart kontrolera) */
	ondrop: () => void;
}

/**
 * Otvara tok logova. Čita se `fetch`om (ne `EventSource`): vidi se status odgovora (429 „previše otvorenih
 * praćenja“), a pukla veza se ne spaja sama ponovno (ponovno spajanje bi opet poslalo zadnjih N redaka). Vraća
 * funkciju za zatvaranje; nakon zatvaranja nijedan handler se više ne poziva.
 */
export function openStream(url: string, h: StreamHandlers, idleMs = STREAM_IDLE_MS): () => void {
	const ctrl = new AbortController();
	let closed = false;
	let watchdog: ReturnType<typeof setTimeout> | null = null;
	const close = () => {
		if (closed) return;
		closed = true;
		if (watchdog) clearTimeout(watchdog);
		ctrl.abort();
	};
	/** kontroler šalje ping svakih 15 s: bez ičega dulje od `idleMs` veza je mrtva (npr. proxy ju je pustio visjeti) */
	const arm = () => {
		if (watchdog) clearTimeout(watchdog);
		watchdog = setTimeout(() => {
			if (closed) return;
			close();
			h.ondrop();
		}, idleMs);
	};
	void (async () => {
		let res: Response;
		// i sam zahtjev može visjeti (proxy bez odgovora): čuvar radi od početka
		arm();
		try {
			res = await fetch(url, {
				credentials: 'same-origin',
				headers: { Accept: 'text/event-stream' },
				signal: ctrl.signal
			});
		} catch {
			if (!closed) {
				close();
				h.ondrop();
			}
			return;
		}
		if (!res.ok || !res.body) {
			let code: string | null = null;
			let message: string | null = null;
			try {
				const body = (await res.json()) as { code?: string; error?: string };
				code = body.code ?? null;
				message = body.error ?? null;
			} catch {
				// tijelo nije JSON
			}
			if (!closed) h.onfail({ status: res.status, code, message });
			close();
			return;
		}
		const reader = res.body.getReader();
		const dec = new TextDecoder();
		let buf = '';
		arm();
		try {
			for (;;) {
				const { done, value } = await reader.read();
				if (closed) return;
				if (done) break;
				arm();
				const r = parseSse(buf + dec.decode(value, { stream: true }));
				buf = r.rest;
				for (const e of r.events) {
					if (closed) return;
					h.onevent(e);
					if (e.type === 'end') {
						close();
						return;
					}
				}
			}
		} catch {
			// prekid čitanja (abort ili mreža)
		}
		if (!closed) {
			close();
			h.ondrop();
		}
	})();
	return close;
}
