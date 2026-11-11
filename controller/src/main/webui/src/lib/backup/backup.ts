import type { BackupSettings, ContainerInfo, Keep } from '../api';

/** Načini backupa (spec 11); bez `backup.mode` u app.yml vrijedi full-stop. */
export const MODES = ['online', 'app-stop', 'full-stop'] as const;
export const DEFAULT_MODE = 'full-stop';

/** Strategije po kontejneru, vrijednosti labele `spaas.backup`. */
export const STRATEGIES = ['postgres', 'mariadb', 'redis', 'sqlite', 'files', 'none'] as const;

/** Strategije koje dumpaju bazu; servis s njima zadano ima tjednu provjeru vraćanja (VerifyService). */
const DATABASES = new Set(['postgres', 'mariadb', 'redis', 'sqlite']);

/** Rasponi klizača retencije. */
export const RETENTION: Record<keyof Keep, { min: number; max: number }> = {
	local: { min: 1, max: 10 },
	daily: { min: 1, max: 30 },
	weekly: { min: 0, max: 12 },
	monthly: { min: 0, max: 24 }
};

/** Zadana retencija kad cilj nije postavljen (isto kao ClusterConfig.BackupTarget.DEFAULT_KEEP). */
export const DEFAULT_KEEP: Keep = { local: 3, daily: 7, weekly: 4, monthly: 6 };

/** Ponuđeni rasporedi; prazan izraz znači zadano (svakih 6 h, a za `_data` od 100 GB naviše dnevno u 03:00). */
export const SCHEDULES = ['', '0 * * * *', '0 */6 * * *', '0 */12 * * *', '0 3 * * *'];

export interface BackupDraft {
	mode: string;
	/** '' je zadani raspored */
	schedule: string;
	keep: Keep;
	verify: boolean;
	/** hookovi, jedna naredba po retku */
	pre: string;
	post: string;
	/** kontejner → strategija */
	strategies: Record<string, string>;
}

export function effectiveMode(b: BackupSettings | null | undefined): string {
	return b?.mode && b.mode.trim() !== '' ? b.mode : DEFAULT_MODE;
}

/** Kao ResticMaintenance.keep: polje koje nije veće od 0 uzima se iz zadane retencije cilja. */
export function effectiveKeep(b: BackupSettings | null | undefined, defaults: Keep): Keep {
	const k = b?.keep;
	if (!k) return { ...defaults };
	const pick = (v: number | undefined, d: number) => (v && v > 0 ? v : d);
	return {
		local: pick(k.local, defaults.local),
		daily: pick(k.daily, defaults.daily),
		weekly: pick(k.weekly, defaults.weekly),
		monthly: pick(k.monthly, defaults.monthly)
	};
}

/** Kao VerifyService.verifySetting: true/false za izričitu vrijednost, null za zadano. */
export function verifySetting(v: string | boolean | null | undefined): boolean | null {
	if (v === null || v === undefined) return null;
	const s = String(v).trim().toLowerCase();
	if (s === '') return null;
	if (['weekly', 'true', 'on', 'yes'].includes(s)) return true;
	if (['off', 'false', 'no', 'none', 'never'].includes(s)) return false;
	return null;
}

/**
 * Tag iz imagea (`gitea/gitea:1.22` → `1.22`, `localhost:5000/x/y:1` → `1`); bez taga `latest`, a uz digest
 * skraćeni digest (`sha256:abcdef123456`).
 */
export function imageTag(image: string | null): string {
	if (!image) return '';
	const at = image.indexOf('@');
	if (at >= 0) return image.slice(at + 1, at + 1 + 'sha256:'.length + 12);
	const slash = image.lastIndexOf('/');
	const colon = image.lastIndexOf(':');
	return colon > slash ? image.slice(colon + 1) : 'latest';
}

export function hasDatabase(strategies: Iterable<string>): boolean {
	for (const s of strategies) if (DATABASES.has(s)) return true;
	return false;
}

export function initialDraft(
	b: BackupSettings | null | undefined,
	containers: ContainerInfo[],
	defaults: Keep
): BackupDraft {
	const strategies = Object.fromEntries(containers.map((c) => [c.name, c.backup]));
	return {
		mode: effectiveMode(b),
		schedule: b?.schedule?.trim() ?? '',
		keep: effectiveKeep(b, defaults),
		verify: verifySetting(b?.verify) ?? hasDatabase(Object.values(strategies)),
		pre: (b?.pre ?? []).join('\n'),
		post: (b?.post ?? []).join('\n'),
		strategies
	};
}

function lines(text: string): string[] | null {
	const out = text
		.split('\n')
		.map((l) => l.trim())
		.filter((l) => l !== '');
	return out.length > 0 ? out : null;
}

const sameKeep = (a: Keep, b: Keep) =>
	a.local === b.local && a.daily === b.daily && a.weekly === b.weekly && a.monthly === b.monthly;

/**
 * Sekcija `backup` za spremanje. Mijenjaju se samo polja koja je korisnik promijenio, pa servis bez backup sekcije
 * ne dobiva izričite zadane vrijednosti (koje bi se kasnije prestale mijenjati sa zadanima klastera).
 */
export function backupForSave(
	original: BackupSettings | null | undefined,
	draft: BackupDraft,
	initial: BackupDraft,
	defaults: Keep
): BackupSettings | null {
	const out: BackupSettings = { ...(original ?? {}) };
	let changed = false;
	if (draft.mode !== initial.mode) {
		out.mode = draft.mode;
		changed = true;
	}
	if (draft.schedule !== initial.schedule) {
		out.schedule = draft.schedule === '' ? null : draft.schedule;
		changed = true;
	}
	if (!sameKeep(draft.keep, initial.keep)) {
		out.keep = keepForSave(original?.keep, draft.keep, defaults);
		changed = true;
	}
	// bez izričite vrijednosti kontroler računa provjeru iz strategija (ima li baza), pa se zapisuje čim kvačica
	// odstupa od te zadane vrijednosti za strategije koje se spremaju
	const explicitVerify = verifySetting(original?.verify) !== null;
	const verifyDiffers = explicitVerify
		? draft.verify !== initial.verify
		: draft.verify !== hasDatabase(Object.values(draft.strategies));
	if (verifyDiffers) {
		out.verify = draft.verify ? 'weekly' : 'off';
		changed = true;
	}
	if (draft.pre.trim() !== initial.pre.trim()) {
		out.pre = lines(draft.pre);
		changed = true;
	}
	if (draft.post.trim() !== initial.post.trim()) {
		out.post = lines(draft.post);
		changed = true;
	}
	return changed ? out : (original ?? null);
}

/**
 * Offsite polja koja nisu bila izričita u app.yml i još su na zadanoj vrijednosti cilja zapisuju se kao 0
 * („uzmi iz cilja“), da promjena jednog klizača ne prikuje ostale zadane vrijednosti. Lokalno je uvijek izričito.
 */
function keepForSave(original: Keep | null | undefined, keep: Keep, defaults: Keep): Keep {
	const field = (k: 'daily' | 'weekly' | 'monthly') => {
		const explicit = (original?.[k] ?? 0) > 0;
		return !explicit && keep[k] === defaults[k] ? 0 : keep[k];
	};
	return { local: keep.local, daily: field('daily'), weekly: field('weekly'), monthly: field('monthly') };
}

export function draftChanged(draft: BackupDraft, initial: BackupDraft): boolean {
	return (
		draft.mode !== initial.mode ||
		draft.schedule !== initial.schedule ||
		!sameKeep(draft.keep, initial.keep) ||
		draft.verify !== initial.verify ||
		draft.pre.trim() !== initial.pre.trim() ||
		draft.post.trim() !== initial.post.trim() ||
		changedStrategies(draft, initial).length > 0
	);
}

export function changedStrategies(draft: BackupDraft, initial: BackupDraft): [string, string][] {
	return Object.entries(draft.strategies).filter(([c, s]) => initial.strategies[c] !== s);
}

const indentOf = (l: string) => l.length - l.trimStart().length;
const isContent = (l: string) => l.trim() !== '' && !l.trimStart().startsWith('#');
const escapeRe = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/**
 * Mijenja vrijednost labele `spaas.backup` kontejnera u compose tekstu, a ostatak datoteke (komentari, redoslijed)
 * ostaje kakav je. Usklađeni servis tu labelu ima na svakom kontejneru (ComposeValidator); kad je ne nađe
 * (npr. labele u jednom retku), vraća null i GUI upućuje na karticu Compose.
 */
export function setBackupLabel(compose: string, container: string, strategy: string): string | null {
	const ls = compose.split('\n');
	const si = ls.findIndex((l) => /^services:\s*(#.*)?\r?$/.test(l));
	if (si < 0) return null;
	const first = ls.slice(si + 1).find(isContent);
	if (!first || indentOf(first) === 0) return null;
	const svcIndent = indentOf(first);
	const keyRe = new RegExp(`^ {${svcIndent}}(["']?)${escapeRe(container)}\\1:\\s*(#.*)?\\r?$`);
	let ci = -1;
	for (let i = si + 1; i < ls.length; i++) {
		if (isContent(ls[i]) && indentOf(ls[i]) < svcIndent) break;
		if (keyRe.test(ls[i])) {
			ci = i;
			break;
		}
	}
	if (ci < 0) return null;
	// izravna djeca kontejnera imaju uvlaku prvog retka njegova bloka; samo njegov `labels:` (ne deploy.labels)
	const end = (from: number, indent: number) => {
		let i = from;
		while (i < ls.length && !(isContent(ls[i]) && indentOf(ls[i]) <= indent)) i++;
		return i;
	};
	const blockEnd = end(ci + 1, svcIndent);
	const child = ls.slice(ci + 1, blockEnd).find(isContent);
	if (!child) return null;
	const childIndent = indentOf(child);
	let li = -1;
	for (let i = ci + 1; i < blockEnd; i++) {
		if (indentOf(ls[i]) === childIndent && /^\s*(["']?)labels\1:\s*(#.*)?\r?$/.test(ls[i])) {
			li = i;
			break;
		}
	}
	if (li < 0) return null;
	const entry = ls.slice(li + 1, blockEnd).find(isContent);
	if (!entry) return null;
	const entryIndent = indentOf(entry);
	// popis smije biti na uvlaci samog `labels:` (- a=b), mapa mora biti dublje
	const listAtSame = entryIndent === childIndent && entry.trimStart().startsWith('-');
	if (entryIndent < childIndent || (entryIndent === childIndent && !listAtSame)) return null;
	const mapRe = /^(\s*)(["']?)spaas\.backup\2(\s*:\s*)(["']?)[A-Za-z-]*\4(\s*(#.*)?\r?)$/;
	const listRe = /^(\s*-\s*)(["']?)spaas\.backup=[A-Za-z-]*\2(\s*(#.*)?\r?)$/;
	for (let i = li + 1; i < blockEnd; i++) {
		if (isContent(ls[i])) {
			const ind = indentOf(ls[i]);
			if (ind < entryIndent || (listAtSame && !ls[i].trimStart().startsWith('-'))) break;
			if (ind !== entryIndent) continue;
		}
		const m = mapRe.exec(ls[i]);
		if (m) {
			ls[i] = `${m[1]}${m[2]}spaas.backup${m[2]}${m[3]}${m[4]}${strategy}${m[4]}${m[5]}`;
			return ls.join('\n');
		}
		const l = listRe.exec(ls[i]);
		if (l) {
			ls[i] = `${l[1]}${l[2]}spaas.backup=${strategy}${l[2]}${l[3]}`;
			return ls.join('\n');
		}
	}
	return null;
}

/** Putanje snimke (`config/app.yml`, `data/web/`) kao stablo u stilu `tree`. */
export function treeText(root: string, paths: string[]): string {
	interface Node {
		name: string;
		children: Node[];
	}
	const top: Node[] = [];
	for (const p of paths) {
		const dir = p.endsWith('/');
		const parts = p.split('/').filter((x) => x !== '');
		let level = top;
		parts.forEach((part, i) => {
			const name = i < parts.length - 1 || dir ? `${part}/` : part;
			let n = level.find((x) => x.name === name);
			if (!n) {
				n = { name, children: [] };
				level.push(n);
			}
			level = n.children;
		});
	}
	const out = [root.endsWith('/') ? root : `${root}/`];
	const walk = (nodes: Node[], prefix: string) => {
		nodes.forEach((n, i) => {
			const last = i === nodes.length - 1;
			out.push(`${prefix}${last ? '└── ' : '├── '}${n.name}`);
			walk(n.children, prefix + (last ? '    ' : '│   '));
		});
	};
	walk(top, '');
	return out.join('\n');
}

/** Veličina u binarnim jedinicama (B, KiB, MiB, GiB, TiB). */
export function bytes(n: number | null | undefined): string {
	if (n === null || n === undefined) return '—';
	const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
	let v = n;
	let u = 0;
	while (v >= 1024 && u < units.length - 1) {
		v /= 1024;
		u++;
	}
	return `${u === 0 ? v : v.toFixed(v < 10 ? 1 : 0)} ${units[u]}`;
}

/** Trajanje u sekundama kao `42 s` ili `3 min 5 s`. */
export function duration(sec: number | null | undefined): string {
	if (sec === null || sec === undefined) return '—';
	if (sec < 60) return `${sec} s`;
	const m = Math.floor(sec / 60);
	const s = sec % 60;
	return s ? `${m} min ${s} s` : `${m} min`;
}
