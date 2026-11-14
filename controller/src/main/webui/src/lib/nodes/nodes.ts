import type { FirewallPort, Issue, NodeMode, NodeProfilesRequest, NodeSummary } from '../api';
import { t } from '../i18n/t';
import { overThreshold, type NodeLoad, type Thresholds } from '../metrics';
import { toast } from '../toast.svelte';

/** Profili koje kontroler dodaje sam (base svakom nodeu, edge edge nodeu) i koji se ne šalju u PUT …/profiles. */
export const AUTO_PROFILES = ['base', 'edge'];

/** Oznake noda kao čipovi: `ključ=vrijednost`, ili samo `ključ` kad vrijednosti nema. */
export function labelChips(labels: Record<string, string> | null | undefined): string[] {
	return Object.entries(labels ?? {}).map(([k, v]) => (v === '' || v === 'true' ? k : `${k}=${v}`));
}

/** Sve oznake svih nodeova, abecedno (za filter). */
export function labelOptions(nodes: NodeSummary[]): string[] {
	return [...new Set(nodes.flatMap((n) => labelChips(n.labels)))].sort();
}

/** Polje „Oznake“ čarobnjaka: `zone=fsn, db` → `{zone: 'fsn', db: ''}`. */
export function parseLabels(text: string): Record<string, string> {
	const out: Record<string, string> = {};
	for (const part of text.split(',')) {
		const p = part.trim();
		if (!p) continue;
		const i = p.indexOf('=');
		if (i < 0) out[p] = '';
		else out[p.slice(0, i).trim()] = p.slice(i + 1).trim();
	}
	return out;
}

export interface ListFilter {
	/** dio imena, adrese ili wg IP-a */
	q: string;
	/** čip oznake (`zone=fsn`) ili prazno */
	label: string;
	/** način rada (`ssh`, `agent`) ili prazno */
	mode?: NodeMode | '';
}

/** Način rada noda; node bez polja (stariji kontroler) radi preko SSH-a. */
export function nodeMode(n: NodeSummary): NodeMode {
	return n.mode === 'agent' ? 'agent' : 'ssh';
}

export function filterNodes(nodes: NodeSummary[], f: ListFilter): NodeSummary[] {
	const q = f.q.trim().toLowerCase();
	return nodes.filter(
		(n) =>
			(!f.label || labelChips(n.labels).includes(f.label)) &&
			(!f.mode || nodeMode(n) === f.mode) &&
			(!q || [n.name, n.address, n.wgIp ?? ''].some((s) => s.toLowerCase().includes(q)))
	);
}

export type SortKey = 'load' | 'name' | 'free' | 'updates' | 'attention';

const SEVERITY: Record<string, number> = { error: 3, warn: 2, info: 1 };

/** Najteža pažnja noda: 3 greška, 2 upozorenje, 1 informacija, 0 ništa. */
export function attentionLevel(issues: Issue[] | undefined): number {
	return Math.max(0, ...(issues ?? []).map((i) => SEVERITY[i.severity] ?? 0));
}

/** Sortiranje popisa; nepoznata vrijednost (npr. RAM nedostupnog noda) ide na kraj. */
/** Opterećenje noda za sortiranje: najveći od CPU-a, RAM-a i diska (%); null bez očitanja. */
export function loadLevel(l: NodeLoad | undefined): number | null {
	const vs = [l?.cpu, l?.mem, l?.disk].filter((v): v is number => v != null && Number.isFinite(v));
	return vs.length ? Math.max(...vs) : null;
}

export function sortNodes(
	nodes: NodeSummary[],
	key: SortKey,
	issues: Record<string, Issue[]> = {},
	loads: Record<string, NodeLoad> = {}
): NodeSummary[] {
	const byName = (a: NodeSummary, b: NodeSummary) => a.name.localeCompare(b.name);
	const desc = (v: (n: NodeSummary) => number) => (a: NodeSummary, b: NodeSummary) => v(b) - v(a) || byName(a, b);
	const cmp = {
		load: desc((n) => loadLevel(loads[n.name]) ?? -1),
		name: byName,
		free: desc((n) => n.memAvailableMb ?? -1),
		updates: desc((n) => (n.updates ? n.updates.security * 1000 + n.updates.available : -1)),
		attention: desc((n) => attentionLevel(issues[n.name]) + (n.provisioning === 'failed' ? 3 : 0))
	}[key];
	return [...nodes].sort(cmp);
}

/** LED noda u popisu: greška pripreme ili pažnje crveno, upozorenje narančasto. */
export function nodeLed(
	n: NodeSummary,
	issues: Issue[] | undefined,
	load?: NodeLoad,
	th?: Thresholds | null
): 'ok' | 'warn' | 'err' {
	if (n.provisioning === 'failed' || load?.state === 'unreachable') return 'err';
	const level = attentionLevel(issues);
	if (level >= 3) return 'err';
	if (level === 2 || n.provisioning === 'running') return 'warn';
	// bilo što iznad praga noda (monitoring.yml): narančasto, i prije nego pažnja potvrdi prag
	if (overThreshold(load, th)) return 'warn';
	return 'ok';
}

/**
 * Bez pusha agenta dulje od ovoga LED upozorava. Push unutar 30 s je zelen, a između 30 i 60 s ostaje prethodno stanje
 * (zeleno): agent šalje svakih 5 s, pa jedan ili dva izgubljena pusha nisu kvar.
 */
const PUSH_STALE_MS = 60_000;

/**
 * LED načina rada: SSH ugašen; agent zelen dok push stiže, narančast kad pusha nema dulje od 60 s ili ga nikad nije
 * bilo. `now` je vrijeme očitanja `lastPush` (ms), da LED ne zastari između dva osvježavanja popisa.
 */
export function modeLed(mode: NodeMode, lastPush: string | null | undefined, now: number): 'ok' | 'warn' | 'off' {
	if (mode !== 'agent') return 'off';
	const at = lastPush ? Date.parse(lastPush) : NaN;
	if (Number.isNaN(at)) return 'warn';
	return now - at <= PUSH_STALE_MS ? 'ok' : 'warn';
}

/** Retci virtualiziranog popisa koje treba nacrtati (uz `overscan` redaka iznad i ispod vidljivih). */
export function visibleRange(
	scrollTop: number,
	viewport: number,
	rowHeight: number,
	count: number,
	overscan = 8
): { start: number; end: number } {
	const rows = Math.ceil(viewport / rowHeight);
	const first = Math.min(Math.floor(scrollTop / rowHeight), Math.max(0, count - rows));
	return { start: Math.max(0, first - overscan), end: Math.min(count, first + rows + overscan) };
}

/** Trajanje u najvećoj cijeloj jedinici (s, min, h, d). */
export function duration(seconds: number): string {
	if (seconds < 60) return t('vrijeme.s', { n: Math.max(0, Math.round(seconds)) });
	if (seconds < 3600) return t('vrijeme.min', { n: Math.floor(seconds / 60) });
	if (seconds < 86400) return t('vrijeme.h', { n: Math.floor(seconds / 3600) });
	return t('vrijeme.d', { n: Math.floor(seconds / 86400) });
}

/** Starost zadnjeg WG handshakea; null znači da ga nikad nije bilo. */
export function handshakeAge(seconds: number | null | undefined): string {
	return seconds === null || seconds === undefined ? t('nodeovi.hsNikad') : t('nodeovi.hsPrije', { v: duration(seconds) });
}

/** Handshake stariji od 3 min (kao NodeAttention) ili nepostojeći je problem. */
export function handshakeStale(seconds: number | null | undefined): boolean {
	return seconds === null || seconds === undefined || seconds > 180;
}

export function sshCommand(n: NodeSummary): string {
	return `ssh -p ${n.sshPort ?? 22} ${n.sshUser || 'root'}@${n.address}`;
}

/**
 * Kopiranje u međuspremnik, uz kratku obavijest; false kad preglednik to ne dopušta (npr. HTTP bez localhosta).
 */
export async function copyText(text: string): Promise<boolean> {
	let ok: boolean;
	try {
		ok = !!navigator.clipboard;
		if (ok) await navigator.clipboard.writeText(text);
	} catch {
		ok = false;
	}
	if (ok) toast(t('toast.kopirano'));
	else toast(t('toast.kopiranjeNije'), undefined, 'warn');
	return ok;
}

export function gb(mb: number | null | undefined, digits = 1): string {
	return mb === null || mb === undefined ? '?' : (mb / 1024).toFixed(digits).replace(/\.0$/, '');
}

export function totals(nodes: NodeSummary[]): { cores: number; memGb: number } {
	return {
		cores: nodes.reduce((a, n) => a + (n.hw?.cores ?? 0), 0),
		memGb: Math.round(nodes.reduce((a, n) => a + (n.memTotalMb ?? n.hw?.memMb ?? 0), 0) / 1024)
	};
}

export interface PlacementChoice {
	name: string;
	freeMb: number | null;
	edge: boolean;
	/** node ne prima nove servise: ponuđen za ručni odabir (uz upozorenje), ali nikad preporučen */
	cordoned: boolean;
}

/**
 * Nodeovi za novi servis, od najviše slobodnog RAM-a; edge samo uz `allowServicesOnEdge`, a node u pripremi nikad.
 * Preporuka je prvi s poznatim RAM-om (inače prvi ponuđeni), uz preskakanje cordoniranih nodeova (`schedulable: false`).
 */
export function placement(
	nodes: NodeSummary[],
	allowEdge: boolean
): { recommended: string | null; choices: PlacementChoice[]; edgeExcluded: string | null } {
	const edge = nodes.find((n) => n.edge);
	const choices = nodes
		.filter((n) => !n.provisioning && (allowEdge || !n.edge))
		.map((n) => ({ name: n.name, freeMb: n.memAvailableMb ?? null, edge: n.edge, cordoned: n.schedulable === false }))
		.sort((a, b) => (b.freeMb ?? -1) - (a.freeMb ?? -1) || a.name.localeCompare(b.name));
	const open = choices.filter((c) => !c.cordoned);
	const known = open.find((c) => c.freeMb !== null);
	return {
		recommended: (known ?? open[0])?.name ?? null,
		choices,
		edgeExcluded: edge && !allowEdge ? edge.name : null
	};
}

export type RollingGroup = 'idle' | 'services' | 'edge';

/** Redoslijed postupnog ažuriranja kao na kontroleru: bez servisa, pa sa servisima, edge zadnji i sam. */
export function rollingOrder(nodes: NodeSummary[], selected: string[]): { group: RollingGroup; nodes: string[] }[] {
	const chosen = nodes.filter((n) => selected.includes(n.name)).sort((a, b) => a.name.localeCompare(b.name));
	const groups: { group: RollingGroup; nodes: string[] }[] = [
		{ group: 'idle', nodes: chosen.filter((n) => !n.edge && n.services.length === 0).map((n) => n.name) },
		{ group: 'services', nodes: chosen.filter((n) => !n.edge && n.services.length > 0).map((n) => n.name) },
		{ group: 'edge', nodes: chosen.filter((n) => n.edge).map((n) => n.name) }
	];
	return groups.filter((g) => g.nodes.length > 0);
}

/** Tijelo PUT …/profiles: bez base i edge, paketi odvojeni zarezom ili razmakom, prazan hook je null. */
export function profileBody(selected: string[], extra: string, hook: string): NodeProfilesRequest {
	return {
		profiles: selected.filter((p) => !AUTO_PROFILES.includes(p)),
		extraPackages: extra.split(/[\s,]+/).filter((p) => p !== ''),
		hook: hook.trim() || null
	};
}

/** Profil `name` pomaknut za jedno mjesto gore (-1) ili dolje (+1); redoslijed je redoslijed spajanja. */
export function moveProfile(list: string[], name: string, dir: -1 | 1): string[] {
	const i = list.indexOf(name);
	const j = i + dir;
	if (i < 0 || j < 0 || j >= list.length) return list;
	const out = [...list];
	[out[i], out[j]] = [out[j], out[i]];
	return out;
}

/** Otisak javnog SSH ključa (`tip base64 [komentar]`) kao `ssh-keygen -lf`: SHA256 bloba, base64 bez `=`. */
export async function sshFingerprint(key: string): Promise<string | null> {
	const blob = key.trim().split(/\s+/)[1];
	if (!blob) return null;
	let bytes: Uint8Array<ArrayBuffer>;
	try {
		bytes = Uint8Array.from(atob(blob), (c) => c.charCodeAt(0));
	} catch {
		return null;
	}
	const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
	return `SHA256:${btoa(String.fromCharCode(...digest)).replace(/=+$/, '')}`;
}

/** Ključ porta iz revizije vatrozida, isti kao FirewallAudit.Port.key na kontroleru. */
export function portKey(p: FirewallPort): string {
	return `${p.port === p.portEnd ? p.port : `${p.port}-${p.portEnd}`}/${p.proto}`;
}

/** Ime OS-a za prikaz: `rocky 9.4`; null kad distribucija nije zapisana (node dodan prije plana 4). */
export function osLabel(n: NodeSummary): string | null {
	return n.os?.id ? `${n.os.id} ${n.os.version ?? ''}`.trim() : null;
}

/**
 * Redoslijed popisa dok je pokazivač nad tablicom: osvježene metrike ne premještaju retke ispod kursora. Kad je
 * `freeze` uključen i skup nodeova je isti, ostaje prethodni redoslijed; inače vrijedi novo sortiranje.
 */
export function stableOrder(prev: string[], sorted: NodeSummary[], freeze: boolean): NodeSummary[] {
	if (!freeze || prev.length !== sorted.length) return sorted;
	const byName = new Map(sorted.map((n) => [n.name, n]));
	if (!prev.every((n) => byName.has(n))) return sorted;
	return prev.map((n) => byName.get(n)!);
}

/** Natpis CPU polja na kućištu noda: s jezgrama kad ih probe zna, inače samo „CPU“ (ne „? cores“). */
export function rackCpuLabel(cores: number | null | undefined): string {
	return cores ? t('node.rackCpu', { n: cores }) : 'CPU';
}
