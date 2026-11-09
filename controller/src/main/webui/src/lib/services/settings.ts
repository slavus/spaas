import type { ContainerInfo, NodeSummary, ServiceDetail, SettingsRequest } from '../api';

/** Rasponi limita (isto kao ServiceSettings na kontroleru): CPU od 0,1 do jezgri noda, memorija od 64 MB do RAM-a. */
export const MIN_CPUS = 0.1;
export const MIN_MEMORY_MB = 64;
export const CPU_STEP = 0.1;
export const MEMORY_STEP = 64;
/** Kad hardver noda nije poznat (probe ga još nije zapisao), klizač ide do ovoga ili do trenutne vrijednosti. */
const FALLBACK_CPUS = 4;
const FALLBACK_MEMORY_MB = 4096;

export interface Limit {
	cpus: number;
	memoryMb: number;
}

export interface Range {
	min: number;
	max: number;
	step: number;
}

export interface Bounds {
	cpus: Range;
	memoryMb: Range;
	/** false: hardver noda nije poznat, gornja granica je procjena */
	known: boolean;
}

export interface SettingsDraft {
	/** dio domene ispred bazne domene; prazno je servis bez domene */
	subdomain: string;
	container: string;
	port: number;
	limits: Record<string, Limit>;
}

/**
 * Klizači limita: od 0,1 jezgre i 64 MB do jezgri i RAM-a noda (`hw` iz proba, inače RAM iz /proc/meminfo). Trenutna
 * vrijednost iznad toga proširuje raspon, da klizač ne bi tiho smanjio limit koji nitko nije dirao.
 */
export function limitBounds(node: NodeSummary | null | undefined, current: Limit): Bounds {
	const cores = node?.hw?.cores ?? null;
	const mem = node?.hw?.memMb ?? node?.memTotalMb ?? null;
	return {
		cpus: { min: MIN_CPUS, max: Math.max(cores ?? FALLBACK_CPUS, current.cpus), step: CPU_STEP },
		memoryMb: { min: MIN_MEMORY_MB, max: Math.max(mem ?? FALLBACK_MEMORY_MB, current.memoryMb), step: MEMORY_STEP },
		known: cores !== null && mem !== null
	};
}

/** Domena bez `.<bazna domena>`; domena izvan bazne ostaje cijela. */
export function subdomainOf(domain: string | null | undefined, baseDomain: string): string {
	if (!domain) return '';
	const suffix = `.${baseDomain}`;
	return baseDomain && domain.endsWith(suffix) ? domain.slice(0, -suffix.length) : domain;
}

export function domainOf(subdomain: string, baseDomain: string): string | null {
	const s = subdomain.trim().toLowerCase();
	if (s === '') return null;
	return !baseDomain || s.endsWith(`.${baseDomain}`) ? s : `${s}.${baseDomain}`;
}

export function initialSettings(
	detail: ServiceDetail,
	containers: ContainerInfo[],
	baseDomain: string
): SettingsDraft {
	const expose = detail.spec.expose;
	return {
		subdomain: subdomainOf(detail.spec.domain, baseDomain),
		container: expose?.container ?? containers[0]?.name ?? '',
		port: expose?.port ?? 80,
		limits: Object.fromEntries(
			containers.map((c) => [c.name, { cpus: c.cpus ?? 1, memoryMb: c.memoryMb ?? 512 }])
		)
	};
}

const cpus = (v: number) => Math.round(v * 100) / 100;

function changedLimits(draft: SettingsDraft, initial: SettingsDraft): Record<string, Limit> {
	const out: Record<string, Limit> = {};
	for (const [c, l] of Object.entries(draft.limits)) {
		const i = initial.limits[c];
		if (!i || cpus(i.cpus) !== cpus(l.cpus) || i.memoryMb !== l.memoryMb) {
			out[c] = { cpus: cpus(l.cpus), memoryMb: Math.round(l.memoryMb) };
		}
	}
	return out;
}

export function settingsChanged(draft: SettingsDraft, initial: SettingsDraft): boolean {
	return (
		draft.subdomain.trim().toLowerCase() !== initial.subdomain.trim().toLowerCase() ||
		draft.container !== initial.container ||
		draft.port !== initial.port ||
		Object.keys(changedLimits(draft, initial)).length > 0
	);
}

/** Mijenja li spremanje Caddy rutu (domenu ili izloženi kontejner), pa traži potvrdu. */
export function routeChanged(draft: SettingsDraft, initial: SettingsDraft): boolean {
	return (
		draft.subdomain.trim().toLowerCase() !== initial.subdomain.trim().toLowerCase() ||
		draft.container !== initial.container ||
		draft.port !== initial.port
	);
}

/**
 * Nakon 409 nova verzija iz gita postaje osnova (trosmjerno): polje koje korisnik nije dirao (nacrt jednak staroj
 * osnovi) uzima novu vrijednost, a korisnikove izmjene ostaju. Kontejneri kojih u novoj verziji nema ispadaju.
 */
export function rebaseSettings(draft: SettingsDraft, old: SettingsDraft, fresh: SettingsDraft): SettingsDraft {
	const pick = <T>(d: T, o: T, f: T): T => (d === o ? f : d);
	const limits: Record<string, Limit> = {};
	for (const [c, f] of Object.entries(fresh.limits)) {
		const d = draft.limits[c];
		const o = old.limits[c];
		limits[c] =
			d && o ? { cpus: pick(d.cpus, o.cpus, f.cpus), memoryMb: pick(d.memoryMb, o.memoryMb, f.memoryMb) } : { ...f };
	}
	return {
		subdomain: pick(draft.subdomain, old.subdomain, fresh.subdomain),
		container: pick(draft.container, old.container, fresh.container),
		port: pick(draft.port, old.port, fresh.port),
		limits
	};
}

/** Port izloženog kontejnera: cijeli broj 1–65535 (prazno polje nije port). */
export function validPort(port: number | null | undefined): boolean {
	return typeof port === 'number' && Number.isInteger(port) && port >= 1 && port <= 65535;
}

/** Tijelo PUT /settings: puna domena (ili null) i samo limiti koji su promijenjeni. */
export function settingsRequest(
	draft: SettingsDraft,
	initial: SettingsDraft,
	baseDomain: string,
	expectedHead: string
): SettingsRequest {
	return {
		domain: domainOf(draft.subdomain, baseDomain),
		expose: { container: draft.container, port: draft.port },
		limits: changedLimits(draft, initial),
		expectedHead
	};
}
