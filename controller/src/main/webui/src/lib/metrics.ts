import type { Thresholds } from './api';

export type { Thresholds } from './api';

/**
 * Tipovi API-ja metrika (`/api/metrics/*`, `/api/attention`) i formatiranje očitanja na hrvatskom. Bez podataka
 * vrijednosti su null (ne nula) i prikazuju se kao crtica.
 */

/** Serija u jednakim koracima: `values[i]` je za `from + i*step` (sekunde); null je praznina. */
export interface Points {
	from: number;
	step: number;
	values: (number | null)[];
}

/** Raspon grafova (`?range=`). */
export type Range = '1h' | '24h' | '7d' | '30d' | '90d';

/**
 * Zadnje očitanje noda: CPU, RAM i najpuniji disk u %, null bez svježeg uzorka. `state`: `ok`, `no-collector`,
 * `stale`, `unreachable`; null dok kontroler node nije čitao.
 */
export interface NodeLoad {
	node: string;
	cpu: number | null;
	mem: number | null;
	disk: number | null;
	state: string | null;
}

/** Vrsta rute u Prometu. */
export type RouteKind = 'service' | 'route' | 'manual' | 'other';

/** Ruta u Prometu: req/s, p95 i 5xx (%) iz zadnje minute, `spark` req/s zadnjih 60 min. */
export interface RouteRow {
	domain: string;
	kind: RouteKind;
	service: string | null;
	container: string | null;
	upstream: string | null;
	upstreamHealthy: boolean | null;
	rps: number | null;
	p95Ms: number | null;
	e5pct: number | null;
	spark: (number | null)[];
}

/** `GET /api/metrics/traffic`: `totals` ima serije `rps` i `e5pct`. */
export interface TrafficView {
	totals: Record<string, Points>;
	routes: RouteRow[];
	certDays: Record<string, number>;
	edge: string | null;
}

/** `GET /api/metrics/overview`; `ts` u sekundama. */
export interface OverviewMetrics {
	rps: number | null;
	e5pct: number | null;
	busiest: NodeLoad[];
	top5: RouteRow[];
	certDays: Record<string, number>;
	nodes: Record<string, NodeLoad>;
	ts: number;
	/** pragovi po nodeu iz monitoring.yml (samo za čitanje) */
	thresholds?: Record<string, Thresholds>;
}

/** Datotečni sustav noda; `avail` je -1 kod starog kolektora. */
export interface Fs {
	mount: string;
	total: number;
	used: number;
	avail: number;
}

/** Servis na nodeu: CPU (% jedne jezgre), RAM i limiti (jezgre, bajtovi), `_data` i backupi u bajtovima. */
export interface ServiceOnNode {
	service: string;
	cpu: number | null;
	mem: number | null;
	cpuLimit: number | null;
	memLimit: number | null;
	dataBytes: number | null;
	backupBytes: number | null;
	/** zadnje mjerenje du (epoch s); null dok nije izmjereno */
	duTs?: number | null;
}

/** `GET /api/metrics/nodes/{name}`: serije `cpu`, `mem`, `disk` (%), `rx`, `tx` (B/s). */
export interface NodeMetricsView {
	now: NodeLoad | null;
	series: Record<string, Points>;
	fs: Fs[];
	memTotal: number | null;
	rxBps: number | null;
	txBps: number | null;
	services: ServiceOnNode[];
	/** pragovi noda iz monitoring.yml (samo za čitanje) */
	thresholds?: Thresholds | null;
}

/** `GET /api/metrics/nodes`: opterećenje i sparkovi zadnjih 60 min po nodeu. */
export interface NodeMetricsAll {
	nodes: Record<string, NodeLoad>;
	cpu: Record<string, (number | null)[]>;
	mem: Record<string, (number | null)[]>;
	disk: Record<string, (number | null)[]>;
	thresholds?: Record<string, Thresholds>;
}

/** Kontejner servisa: CPU (% jedne jezgre), RAM (bajtovi), limiti (jezgre, bajtovi; null bez limita). */
export interface ContainerNow {
	container: string;
	name: string | null;
	state: string | null;
	cpu: number | null;
	mem: number | null;
	cpuLimit: number | null;
	memLimit: number | null;
}

/** Promet domene u zadnjoj minuti: req/s, 5xx u sekundi, p95 u ms. */
export interface HostNow {
	rps: number;
	e5: number;
	p95Ms: number | null;
}

/**
 * `GET /api/metrics/services/{name}`: serije `cpu`, `mem` (i `cpu:<kontejner>`, `mem:<kontejner>`), za izloženi
 * servis `rps` i `p95`.
 */
export interface ServiceMetricsView {
	series: Record<string, Points>;
	containers: ContainerNow[];
	dataBytes: number | null;
	backupBytes: number | null;
	/** zadnje mjerenje du (epoch s); null dok nije izmjereno */
	duTs?: number | null;
	domain: string | null;
	traffic: HostNow | null;
}

/** Stavka „treba pažnju“ iz `GET /api/attention` (već filtrirana po pravima). */
export interface AttentionItem {
	key: string;
	source: 'drift' | 'apply' | 'service' | 'node' | 'cluster' | 'upgrade';
	kind: string;
	severity: 'error' | 'warn' | 'info';
	subject: string;
	node: string | null;
	driftKind: string | null;
	ref: string | null;
	message: string;
	since: string;
}

const LOCALE = 'hr-HR';

const num = (digits: number) =>
	new Intl.NumberFormat(LOCALE, { maximumFractionDigits: digits, minimumFractionDigits: 0 });
const n0 = num(0);
const n1 = num(1);

const DASH = '–';

/** Zahtjevi u sekundi: ispod 10 jedna decimala. */
export function fmtRate(v: number | null | undefined): string {
	if (v == null || !Number.isFinite(v)) return DASH;
	return (Math.abs(v) < 10 ? n1 : n0).format(v);
}

const UNITS = ['B', 'K', 'M', 'G', 'T'];

/** Bajtovi u binarnim jedinicama (K, M, G, T = 1024): „512 M“, „1,5 G“. */
export function fmtBytes(v: number | null | undefined): string {
	if (v == null || !Number.isFinite(v)) return DASH;
	let x = Math.abs(v);
	let i = 0;
	while (x >= 1024 && i < UNITS.length - 1) {
		x /= 1024;
		i++;
	}
	const s = (i > 0 && x < 10 ? n1 : n0).format(x);
	return `${v < 0 ? '-' : ''}${s} ${UNITS[i]}`;
}

/** Milisekunde; od 1000 ms u sekundama. */
export function fmtMs(v: number | null | undefined): string {
	if (v == null || !Number.isFinite(v)) return DASH;
	return v >= 1000 ? `${n1.format(v / 1000)} s` : `${n0.format(v)} ms`;
}

/** Postotak: ispod 10 jedna decimala („0,4 %“), inače cijeli („75 %“). */
export function fmtPct(v: number | null | undefined): string {
	if (v == null || !Number.isFinite(v)) return DASH;
	return `${(Math.abs(v) < 10 ? n1 : n0).format(v)} %`;
}

/** Iznad praga (zadano 75 %): narančasti mjerač i LED. */
export function hot(v: number | null | undefined, prag = 75): boolean {
	return v != null && Number.isFinite(v) && v > prag;
}

/** Zadani pragovi (kao `Thresholds.DEFAULTS` na kontroleru) dok pravi nisu poznati. */
export const DEFAULT_THRESHOLDS: Thresholds = { cpu: 75, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 };

/** Je li očitanje noda iznad praga (CPU, RAM ili disk; disk prema pragu upozorenja, ne kritičnom). */
export function overThreshold(l: Pick<NodeLoad, 'cpu' | 'mem' | 'disk'> | null | undefined, th?: Thresholds | null): boolean {
	const t = th ?? DEFAULT_THRESHOLDS;
	return hot(l?.cpu, t.cpu) || hot(l?.mem, t.mem) || hot(l?.disk, t.disk);
}

/** Starost mjerenja u minutama (epoch s); null bez vremena. */
export function ageMinutes(ts: number | null | undefined, nowMs = Date.now()): number | null {
	if (ts == null) return null;
	return Math.max(0, Math.round((nowMs / 1000 - ts) / 60));
}

/** Zadnja poznata vrijednost serije (null kad je nema). */
export function lastValue(p: Points | null | undefined): number | null {
	if (!p) return null;
	for (let i = p.values.length - 1; i >= 0; i--) {
		const v = p.values[i];
		if (v != null) return v;
	}
	return null;
}

/** Serija pomnožena s `k` (npr. bajtovi u postotke limita); praznine ostaju. */
export function scaled(p: Points, k: number): Points {
	return { ...p, values: p.values.map((v) => (v == null ? null : v * k)) };
}

/** Prazna serija za raspon (graf bez podataka). */
export function emptyPoints(): Points {
	return { from: 0, step: 60, values: [] };
}

/** Rute po req/s (najprometnije prve, bez podataka na kraju), pa po domeni; `_other` uvijek zadnji. */
export function sortedRoutes(routes: RouteRow[]): RouteRow[] {
	return [...routes].sort((a, b) => {
		if ((a.kind === 'other') !== (b.kind === 'other')) return a.kind === 'other' ? 1 : -1;
		const ra = a.rps ?? -1;
		const rb = b.rps ?? -1;
		return rb - ra || a.domain.localeCompare(b.domain);
	});
}

/**
 * Certifikat bazne domene za zaglavlje Prometa: najmanje dana među domenama `baza` i `*.baza`; bez bazne domene
 * certifikat koji prvi istječe. null kad nema podataka.
 */
export function baseCert(
	certDays: Record<string, number>,
	base: string | null
): { domain: string; days: number } | null {
	const all = Object.entries(certDays ?? {});
	const own = base ? all.filter(([d]) => d === base || d.endsWith(`.${base}`)) : [];
	const pick = (own.length > 0 ? own : all).sort((a, b) => a[1] - b[1])[0];
	if (!pick) return null;
	return { domain: own.length > 0 && base ? `*.${base}` : pick[0], days: pick[1] };
}
