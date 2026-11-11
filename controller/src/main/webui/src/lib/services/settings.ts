import type { ContainerInfo, L4Entry, L4Tls, NodeSummary, ServiceDetail, SettingsRequest } from '../api';
import { l4Error, portSetChange } from '../l4';

/** Rasponi limita (isto kao ServiceSettings na kontroleru): CPU od 0,1 do jezgri noda, memorija od 64 MB do RAM-a. */
export const MIN_CPUS = 0.1;
export const MIN_MEMORY_MB = 64;
export const CPU_STEP = 0.1;
export const MEMORY_STEP = 64;
/** Kad hardver noda nije poznat (probe ga još nije zapisao), klizač ide do ovoga ili do trenutne vrijednosti. */
const FALLBACK_CPUS = 4;
const FALLBACK_MEMORY_MB = 4096;

/** Kao ComposeValidator.HOSTNAME: RFC 1123 oznake, vršna domena slovima, bez zamjenskog znaka. */
const LABEL = /^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/;
const HOSTNAME = /^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;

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
	/** bazna domena klastera u trenutku učitavanja */
	base: string;
	/** true: `domainInput` je cijela (vlastita) domena; false: jedna oznaka ispred bazne domene */
	custom: boolean;
	/** prazno je servis bez domene */
	domainInput: string;
	container: string;
	port: number;
	limits: Record<string, Limit>;
	/** L4 rute servisa (app.yml l4); host port dodjeljuje kontroler */
	l4: L4Row[];
	/** tim servisa (`labels.tim`); prazno: bez tima */
	team: string;
}

/** L4 zapis u nacrtu; `sni` prazno: bez SNI-ja */
export interface L4Row {
	port: number;
	protocol: 'tcp' | 'udp';
	container: string;
	containerPort: number;
	tls: L4Tls;
	sni: string;
}

/** Ključ poruke za neispravan L4 zapis ili null (kontroler provjerava isto, i sudare portova). */
export function l4RowError(r: L4Row): string | null {
	const e = l4Error({ port: r.port, protocol: r.protocol, tls: r.protocol === 'udp' ? 'none' : r.tls, sni: r.sni });
	if (e) return e;
	if (!Number.isInteger(r.containerPort) || r.containerPort < 1 || r.containerPort > 65535) {
		return 'l4.portKontejnera';
	}
	return null;
}

function l4Entry(r: L4Row): L4Entry {
	const tls = r.protocol === 'udp' ? 'none' : r.tls;
	const sni = r.sni.trim().toLowerCase();
	return {
		port: r.port,
		protocol: r.protocol,
		container: r.container,
		containerPort: r.containerPort,
		tls,
		sni: tls === 'none' || sni === '' ? null : sni
	};
}

function l4Changed(draft: SettingsDraft, initial: SettingsDraft): boolean {
	return JSON.stringify(draft.l4.map(l4Entry)) !== JSON.stringify(initial.l4.map(l4Entry));
}

/** L4 portovi servisa koji nestaju ili dolaze (promjena skupa rekreira Caddy, pa GUI traži potvrdu). */
export function l4PortsChanged(draft: SettingsDraft, initial: SettingsDraft): { added: string[]; removed: string[] } {
	const keys = (d: SettingsDraft) => d.l4.map((r) => `${r.port}/${r.protocol}`);
	return portSetChange(keys(initial), keys(draft));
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

/** Oznaka ispred bazne domene kad je domena točno jedna razina ispod nje, inače null. */
function labelUnder(domain: string, base: string): string | null {
	const suffix = `.${base}`;
	if (!base || !domain.endsWith(suffix)) return null;
	const label = domain.slice(0, -suffix.length);
	return label !== '' && !label.includes('.') ? label : null;
}

/**
 * Domena koju nacrt znači (mala slova, bez razmaka) ili null bez domene. Vlastita se šalje cijela; u načinu bazne
 * domene dodaje se `.<bazna>` samo oznaci bez točke (vrijednost s točkom je greška, vidi {@link domainError}).
 */
export function draftDomain(draft: SettingsDraft, base: string = draft.base): string | null {
	const v = draft.domainInput.trim().toLowerCase();
	if (v === '') return null;
	if (draft.custom || !base) return v;
	return v.includes('.') ? v : `${v}.${base}`;
}

/** Ključ poruke za neispravnu domenu ili null. */
export function domainError(draft: SettingsDraft, base: string = draft.base): string | null {
	const v = draft.domainInput.trim().toLowerCase();
	if (v === '') return null;
	if (!draft.custom && base) {
		if (v.includes('.')) return 'servisPostavke.jedanDio';
		return LABEL.test(v) ? null : 'servisPostavke.domenaNeispravna';
	}
	return HOSTNAME.test(v) && v.length <= 253 ? null : 'servisPostavke.domenaNeispravna';
}

/** Prebacivanje načina: ista domena u novom zapisu (bazna oznaka ↔ cijela domena). */
export function switchDomainMode(draft: SettingsDraft, custom: boolean): SettingsDraft {
	if (draft.custom === custom) return draft;
	const d = domainError(draft) === null ? draftDomain(draft) : null;
	if (custom) return { ...draft, custom, domainInput: d ?? draft.domainInput.trim() };
	return { ...draft, custom, domainInput: d === null ? '' : (labelUnder(d, draft.base) ?? '') };
}

export function initialSettings(
	detail: ServiceDetail,
	containers: ContainerInfo[],
	baseDomain: string
): SettingsDraft {
	const expose = detail.spec.expose;
	const domain = detail.spec.domain ?? '';
	const label = domain ? labelUnder(domain, baseDomain) : '';
	return {
		base: baseDomain,
		custom: label === null,
		domainInput: label ?? domain,
		container: expose?.container ?? containers[0]?.name ?? '',
		port: expose?.port ?? 80,
		limits: Object.fromEntries(
			containers.map((c) => [c.name, { cpus: c.cpus ?? 1, memoryMb: c.memoryMb ?? 512 }])
		),
		l4: (detail.spec.l4 ?? []).map((l) => ({
			port: l.port,
			protocol: l.protocol,
			container: l.container,
			containerPort: l.containerPort,
			tls: l.tls ?? 'none',
			sni: l.sni ?? ''
		})),
		team: detail.spec.labels?.tim ?? ''
	};
}

/**
 * Domena u čarobnjaku novog servisa: vrijednost s točkom je cijela domena (vlastita ili već s baznom), a bez točke
 * poddomena bazne domene; `.<bazna>` se nikad ne dodaje vrijednosti s točkom.
 */
export function wizardDomain(value: string, base: string): string | null {
	const v = value.trim().toLowerCase();
	if (v === '') return null;
	return v.includes('.') || !base ? v : `${v}.${base}`;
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

/** Mijenja li spremanje Caddy rutu (domenu ili izloženi kontejner), pa traži potvrdu. */
export function routeChanged(draft: SettingsDraft, initial: SettingsDraft): boolean {
	return (
		draftDomain(draft) !== draftDomain(initial) ||
		draft.container !== initial.container ||
		draft.port !== initial.port
	);
}

export function settingsChanged(draft: SettingsDraft, initial: SettingsDraft): boolean {
	return (
		routeChanged(draft, initial) ||
		Object.keys(changedLimits(draft, initial)).length > 0 ||
		l4Changed(draft, initial) ||
		draft.team.trim() !== initial.team.trim()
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
	const domainUntouched = draftDomain(draft) === draftDomain(old);
	return {
		base: fresh.base,
		custom: domainUntouched ? fresh.custom : draft.custom,
		domainInput: domainUntouched ? fresh.domainInput : draft.domainInput,
		container: pick(draft.container, old.container, fresh.container),
		port: pick(draft.port, old.port, fresh.port),
		limits,
		l4: l4Changed(draft, old) ? draft.l4 : fresh.l4,
		team: pick(draft.team, old.team, fresh.team)
	};
}

/** Port izloženog kontejnera: cijeli broj 1–65535 (prazno polje nije port). */
export function validPort(port: number | null | undefined): boolean {
	return typeof port === 'number' && Number.isInteger(port) && port >= 1 && port <= 65535;
}

/**
 * Tijelo PUT /settings: `domain` samo kad se mijenja (prazan tekst uklanja domenu) i samo limiti koji su
 * promijenjeni. `expose` samo kad korisnik mijenja izloženi kontejner ili port, ili servis ima (ili dobiva) domenu;
 * inače null (backend zadržava postojeći), pa interni servis ne dobiva izloženi kontejner iz zadanih vrijednosti
 * obrasca (prvi kontejner, port 80).
 */
export function settingsRequest(
	draft: SettingsDraft,
	initial: SettingsDraft,
	baseDomain: string,
	expectedHead: string
): SettingsRequest {
	const domain = draftDomain(draft, baseDomain);
	const exposeChanged = draft.container !== initial.container || draft.port !== initial.port;
	const out: SettingsRequest = {
		expose: exposeChanged || domain !== null ? { container: draft.container, port: draft.port } : null,
		limits: changedLimits(draft, initial),
		expectedHead
	};
	if (domain !== draftDomain(initial, baseDomain)) out.domain = domain ?? '';
	if (l4Changed(draft, initial)) out.l4 = draft.l4.map(l4Entry);
	// tim samo kad se mijenja; prazan tekst uklanja labels.tim
	if (draft.team.trim() !== initial.team.trim()) out.team = draft.team.trim();
	return out;
}
