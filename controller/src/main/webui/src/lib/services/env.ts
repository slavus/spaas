import type { EnvEntry } from '../api';

/**
 * Redak kartice .env. `hidden`: vrijednost postojeće tajne preglednik ne zna; prazna `value` tada znači „zadrži staru“.
 * `comment`: redovi komentara i prazni redovi prije varijable (`\n` između redova), null kad ih nema.
 */
export interface EnvRow {
	key: string;
	value: string;
	secret: boolean;
	existing: boolean;
	hidden: boolean;
	comment: string | null;
	/** kvačica „tajna“ ručno postavljena; dok nije, nov redak prati zadanu oznaku iz imena */
	touched?: boolean;
	/** „isprazni“: skrivena tajna se sprema kao prazna (inače prazno znači „zadrži staru“) */
	cleared?: boolean;
}

/** oznaka skrivene tajne u tekstnom načinu i u komentarima s kontrolera */
export const MASK = '••••';

const KEY = /^[A-Za-z_][A-Za-z0-9_]*$/;
const RAW = /^[A-Za-z0-9_./:@+-]*$/;
const DIRECTIVE = /^# spaas:(secret|plain) ([A-Za-z_][A-Za-z0-9_]*)$/;
const ALPHABET = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789';

/** Kao `EnvFile.isSecretKey` na kontroleru: PASS, SECRET, KEY ili TOKEN u imenu, ili PW / _PW / _PWD na kraju. */
export function isSecretKey(key: string): boolean {
	const k = key.toUpperCase();
	return (
		k.includes('PASS') ||
		k.includes('SECRET') ||
		k.includes('KEY') ||
		k.includes('TOKEN') ||
		k === 'PW' ||
		k.endsWith('_PW') ||
		k.endsWith('_PWD')
	);
}

/**
 * 32 znaka iz [A-Za-z0-9] iz `crypto.getRandomValues`. Bajtovi ≥ 248 (4 × 62) se odbacuju, pa je svaki znak
 * jednako vjerojatan (bez pristranosti modula).
 */
export function generateSecret(
	fill: (a: Uint8Array<ArrayBuffer>) => Uint8Array = (a) => crypto.getRandomValues(a),
	length = 32
): string {
	const limit = 256 - (256 % ALPHABET.length);
	let out = '';
	while (out.length < length) {
		for (const b of fill(new Uint8Array(64))) {
			if (b < limit && out.length < length) out += ALPHABET[b % ALPHABET.length];
		}
	}
	return out;
}

export function envRowsFrom(env: EnvEntry[]): EnvRow[] {
	return env.map((e) => ({
		key: e.key,
		value: e.value ?? '',
		secret: e.secret,
		existing: true,
		hidden: e.secret && e.value === null,
		comment: e.comment ?? null
	}));
}

/** Ključevi koji se u tablici ponavljaju (kontroler ih odbija). */
export function duplicateKeys(rows: EnvRow[]): string[] {
	const seen = new Set<string>();
	const dup: string[] = [];
	for (const r of rows) {
		const k = r.key.trim();
		if (!k) continue;
		if (seen.has(k) && !dup.includes(k)) dup.push(k);
		seen.add(k);
	}
	return dup;
}

function quote(v: string): string {
	if (RAW.test(v)) return v;
	return v.includes("'") ? `"${v}"` : `'${v}'`;
}

/**
 * Tablica kao .env tekst: komentari na svom mjestu, ručna oznaka tajne kao `# spaas:secret|plain KLJUČ` (samo kad
 * se razlikuje od zadane iz imena), skrivena tajna kao `KLJUČ=••••`. `hiddenMark` (korisnik bez prava čitanja tajni):
 * skrivena tajna je `KLJUČ=` s redom `hiddenMark` iznad, a prazno tada znači „zadrži staru“ (šalje se kao null).
 */
export function rowsToText(rows: EnvRow[], footer: string | null, hiddenMark: string | null = null): string {
	const lines: string[] = [];
	for (const r of rows) {
		if (r.comment !== null) lines.push(...r.comment.split('\n'));
		if (r.secret !== isSecretKey(r.key)) lines.push(`# spaas:${r.secret ? 'secret' : 'plain'} ${r.key}`);
		const keep = r.hidden && r.value === '' && !r.cleared;
		if (keep && hiddenMark) {
			lines.push(hiddenMark);
			lines.push(`${r.key}=`);
		} else {
			lines.push(`${r.key}=${keep ? MASK : quote(r.value)}`);
		}
	}
	if (footer !== null) lines.push(...footer.split('\n'));
	return lines.length ? lines.join('\n') + '\n' : '';
}

export interface ParsedEntry {
	key: string;
	value: string;
	comment: string | null;
	/** ručna oznaka iz `# spaas:` reda; undefined kad je nema */
	secret?: boolean;
	/** broj reda (od 1) zadnje pojave ključa */
	line: number;
}

/**
 * Red koji se ne može prenijeti: `format` nije KLJUČ=vrijednost, `quote` navodnik nije zatvoren, `mask` oznaka skrivene
 * tajne za ključ koji nije skrivena tajna. Nikad ne sadrži vrijednost.
 */
export interface Invalid {
	line: number;
	kind: 'format' | 'quote' | 'mask';
	key?: string;
}

export interface ParsedEnv {
	entries: ParsedEntry[];
	footer: string | null;
	/** ključevi koji se pojavljuju više puta; vrijedi zadnja vrijednost */
	duplicates: string[];
	/** redovi koji se ne mogu parsirati */
	invalid: Invalid[];
}

/** Vrijednost iza `=`: navodnici, komentar iza nenavodne vrijednosti (` #`); null kad navodnik nije zatvoren. */
function parseValue(raw: string): { value: string; inline: string | null } | null {
	const s = raw.trimStart();
	const q = s[0];
	if (q === "'" || q === '"') {
		const end = s.indexOf(q, 1);
		if (end < 0) return null;
		const rest = s.slice(end + 1).trim();
		if (rest && !rest.startsWith('#')) return null;
		return { value: s.slice(1, end), inline: rest || null };
	}
	const hash = s.search(/\s#/);
	if (hash >= 0) return { value: s.slice(0, hash).trimEnd(), inline: s.slice(hash).trim() };
	return { value: s.trimEnd(), inline: null };
}

/**
 * Tolerantno čitanje .env teksta (uvoz i tekstni način): `export` ispred ključa, jednostruki i dvostruki navodnici,
 * `\r\n`, komentar iza vrijednosti (postaje red komentara prije varijable). Ništa se ne gubi tiho: dupli ključevi i
 * neispravni redovi se vraćaju za prikaz.
 */
export function parseEnv(text: string): ParsedEnv {
	const src = text.replace(/\r\n?/g, '\n');
	const lines = src.endsWith('\n') ? src.slice(0, -1).split('\n') : src.split('\n');
	if (src === '') lines.length = 0;
	const entries: ParsedEntry[] = [];
	const flags = new Map<string, boolean>();
	const duplicates: string[] = [];
	const invalid: Invalid[] = [];
	let pending: string[] = [];
	lines.forEach((line, i) => {
		const n = i + 1;
		const directive = DIRECTIVE.exec(line.trim());
		if (directive) {
			flags.set(directive[2], directive[1] === 'secret');
			return;
		}
		if (line.trim() === '') {
			pending.push('');
			return;
		}
		if (line.trimStart().startsWith('#')) {
			pending.push(line);
			return;
		}
		let body = line.trim();
		if (/^export\s/.test(body)) body = body.slice('export'.length).trimStart();
		const eq = body.indexOf('=');
		const key = eq > 0 ? body.slice(0, eq).trim() : '';
		if (!KEY.test(key)) {
			invalid.push({ line: n, kind: 'format' });
			return;
		}
		const parsed = parseValue(body.slice(eq + 1));
		if (!parsed) {
			invalid.push({ line: n, kind: 'quote', key });
			return;
		}
		if (parsed.inline) pending.push(parsed.inline);
		const comment = pending.length ? pending.join('\n') : null;
		pending = [];
		const prev = entries.find((e) => e.key === key);
		if (prev) {
			if (!duplicates.includes(key)) duplicates.push(key);
			prev.value = parsed.value;
			prev.line = n;
			if (comment !== null) prev.comment = prev.comment === null ? comment : `${prev.comment}\n${comment}`;
		} else {
			entries.push({ key, value: parsed.value, comment, line: n });
		}
	});
	for (const e of entries) if (flags.has(e.key)) e.secret = flags.get(e.key);
	return { entries, footer: pending.length ? pending.join('\n') : null, duplicates, invalid };
}

export interface TextResult {
	rows: EnvRow[];
	footer: string | null;
	duplicates: string[];
	invalid: Invalid[];
}

/** Komentar bez reda `hiddenMark` na kraju (oznaka skrivene tajne iz {@link rowsToText}); null kad ništa ne ostane. */
function withoutMark(comment: string | null, hiddenMark: string | null): string | null {
	if (comment === null || !hiddenMark) return comment;
	const lines = comment.split('\n');
	if (lines[lines.length - 1].trim() !== hiddenMark) return comment;
	lines.pop();
	return lines.length ? lines.join('\n') : null;
}

/**
 * Tekst natrag u tablicu. `KLJUČ=••••` zadržava skrivenu tajnu iz `base`; ista oznaka za ključ koji nije skrivena
 * tajna je greška (vrijednost bi postala doslovno „••••“). Red `hiddenMark` iznad skrivene tajne nije komentar.
 */
export function textToRows(text: string, base: EnvRow[], hiddenMark: string | null = null): TextResult {
	const p = parseEnv(text);
	const invalid = [...p.invalid];
	const rows: EnvRow[] = [];
	for (const e of p.entries) {
		const before = base.find((r) => r.key === e.key);
		const hidden = before?.hidden ?? false;
		if (e.value === MASK && !hidden) {
			invalid.push({ line: e.line, kind: 'mask', key: e.key });
			continue;
		}
		// prazno kod skrivene tajne zadržava staru vrijednost, osim ako je redak već izričito ispražnjen
		const cleared = hidden && e.value === '' && before?.cleared === true;
		rows.push({
			key: e.key,
			value: hidden && e.value === MASK ? '' : e.value,
			secret: e.secret ?? isSecretKey(e.key),
			existing: before?.existing ?? false,
			hidden,
			comment: hidden ? withoutMark(e.comment, hiddenMark) : e.comment,
			...(cleared ? { cleared } : {})
		});
	}
	invalid.sort((a, b) => a.line - b.line);
	return { rows, footer: p.footer, duplicates: p.duplicates, invalid };
}

export interface ImportPreview {
	added: string[];
	changed: string[];
	same: string[];
	duplicates: string[];
	invalid: Invalid[];
	entries: ParsedEntry[];
}

/** Pregled uvoza prije primjene; skrivena tajna s novom vrijednošću je uvijek „promijenjena“. */
export function importPreview(rows: EnvRow[], text: string): ImportPreview {
	const p = parseEnv(text);
	const out: ImportPreview = { added: [], changed: [], same: [], duplicates: p.duplicates, invalid: p.invalid, entries: p.entries };
	for (const e of p.entries) {
		const r = rows.find((x) => x.key.trim() === e.key);
		if (!r) out.added.push(e.key);
		else if (r.hidden ? e.value === MASK : r.value === e.value) out.same.push(e.key);
		else out.changed.push(e.key);
	}
	return out;
}

/** Primjena pregledanog uvoza: promijenjeni ključevi dobivaju novu vrijednost, novi se dodaju na kraj. */
export function applyImport(rows: EnvRow[], preview: ImportPreview): EnvRow[] {
	const out = rows.map((r) => ({ ...r }));
	for (const e of preview.entries) {
		if (preview.changed.includes(e.key)) {
			const r = out.find((x) => x.key.trim() === e.key)!;
			r.value = e.value;
			if (e.secret !== undefined) r.secret = e.secret;
		} else if (preview.added.includes(e.key)) {
			out.push({
				key: e.key,
				value: e.value,
				secret: e.secret ?? isSecretKey(e.key),
				existing: false,
				hidden: false,
				comment: e.comment
			});
		}
	}
	return out;
}
