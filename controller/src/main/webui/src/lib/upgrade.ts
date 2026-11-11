import type { ContainerUpgradeOptions, Issue, ServiceSummary, UpgradeHint, UpgradeOptions } from './api';
import { t } from './i18n/t';
import { duration } from './nodes/nodes';

/** Tag skraćen kao u mockupu: dulji od 20 znakova postaje 18 znakova i „…“. */
export const shortTag = (tag: string): string => (tag.length > 20 ? `${tag.slice(0, 18)}…` : tag);

/** Oznaka u stupcu stanja i na detalju, npr. „17-alpine dostupan“. */
export function upgradeLabel(hint: UpgradeHint): string {
	return t('nadogradnja.dostupan', { tag: shortTag(hint.tag) });
}

export const hasUpgrade = (s: ServiceSummary): boolean => !!s.upgrade;

/** Najnoviji kandidat kontejnera (popis je uzlazan) ili '' kad novijih nema. */
export const newestTag = (c: ContainerUpgradeOptions | undefined): string => c?.newer.at(-1)?.tag ?? '';

/**
 * Kontejner koji kartica Nadogradnja prvo nudi: onaj iz oznake „X dostupan“, inače prvi s novijim tagom, inače prvi.
 */
export function defaultContainer(options: UpgradeOptions, hint: UpgradeHint | null | undefined): string {
	const cs = options.containers;
	const fromHint = hint ? cs.find((c) => c.container === hint.container && c.newer.length > 0) : undefined;
	return (fromHint ?? cs.find((c) => c.newer.length > 0) ?? cs[0])?.container ?? '';
}

/** Glavna verzija iz taga za tekst upozorenja (`16-alpine` → `16`); cijeli tag kad ne počinje brojem. */
export const majorOf = (tag: string): string => /^v?(\d+)/.exec(tag)?.[1] ?? tag;

/** Stanje predmemorije tagova: greška registryja (tagovi su zadnji poznati), zadnja provjera ili još ništa. */
export function registryStatus(c: ContainerUpgradeOptions, now: number = Date.now()): string {
	const age = c.checkedAt ? duration((now - new Date(c.checkedAt).getTime()) / 1000) : null;
	if (c.error) {
		return age
			? t('nadogradnja.registryGreska', { greska: c.error, prije: age })
			: t('nadogradnja.registryGreskaNikad', { greska: c.error });
	}
	return age ? t('nadogradnja.zadnjaProvjera', { prije: age }) : t('nadogradnja.nijeProvjereno');
}

/**
 * Stari tag iz naslova posla nadogradnje („Nadogradnja svc (k: a na b)“), za poruku nakon povratka kad je posao
 * pokrenut iz druge kartice preglednika; null kad naslov nije tog oblika.
 */
export function fromTagOfJob(title: string): string | null {
	return /\([^():]+: (\S+) na \S+\)$/.exec(title)?.[1] ?? null;
}

/** Vrste pažnje koje `DELETE …/upgrade/attention` uklanja (UpgradeRuns.ATTENTION_KIND, FAILED_KIND). */
export const UPGRADE_ATTENTION_KINDS = ['upgrade-interrupted', 'upgrade-failed'];
/** Nedovršena nova glavna verzija Postgresa ili povratak (KeptDirs.PG_MAJOR_KIND, servis ostaje zauzet). */
export const PG_MAJOR_ATTENTION_KIND = 'pg-major-unresolved';
/** Prekinuto ili neuspjelo premještanje (MoveRuns); „Pregledano“ je u Postavkama (`DELETE …/move/attention`). */
export const MOVE_ATTENTION_KINDS = ['move-interrupted', 'move-failed'];
/** Nepoznato stanje commita premještanja (MoveRuns.UNKNOWN_KIND): servis je čuvan, bez „Pregledano“. */
export const MOVE_UNKNOWN_KIND = 'move-commit-unknown';

/**
 * Pažnja nadogradnje iz `ServiceSummary.attention` (prekinuta ili neuspjela nadogradnja). Gumb „Pregledano“ je
 * briše na kontroleru.
 */
export const upgradeAttention = (attention: Issue[] | undefined): string[] =>
	(attention ?? []).filter((a) => UPGRADE_ATTENTION_KINDS.includes(a.kind)).map((a) => a.message);

/**
 * Pažnja nedovršene nove glavne verzije Postgresa (stari ili trenutni podaci su u `_old/`). Pušta je samo zasebna
 * potvrda (`DELETE …/upgrade/pg-major`), kad kontroler na nodeu provjeri da je upisani direktorij na mjestu.
 */
export const pgMajorAttention = (attention: Issue[] | undefined): string[] =>
	(attention ?? []).filter((a) => a.kind === PG_MAJOR_ATTENTION_KIND).map((a) => a.message);

/** Stari direktorij koji se ne briše automatski ili nije obrisan (KeptDirs.KEPT_DIR_KIND). */
export const KEPT_DIR_ATTENTION_KIND = 'kept-dir';

/**
 * Pažnja starih direktorija: nestaje kad ih admin ručno ukloni s noda i to potvrdi (kontroler provjerava da ih nema,
 * `DELETE …/upgrade/kept-dirs`).
 */
export const keptDirAttention = (attention: Issue[] | undefined): string[] =>
	(attention ?? []).filter((a) => a.kind === KEPT_DIR_ATTENTION_KIND).map((a) => a.message);

/**
 * Kartica detalja servisa na kojoj se pažnja vrste `kind` rješava: nadogradnja i Postgres na kartici Nadogradnja,
 * premještanje u Postavkama, backup na kartici Backup; null kad za nju nema posebne kartice.
 */
export function attentionTab(kind: string): string | null {
	if (UPGRADE_ATTENTION_KINDS.includes(kind) || kind === PG_MAJOR_ATTENTION_KIND || kind === KEPT_DIR_ATTENTION_KIND)
		return 'nadogradnja';
	if (MOVE_ATTENTION_KINDS.includes(kind) || kind === MOVE_UNKNOWN_KIND || kind.startsWith('move-')) return 'postavke';
	if (/^(backup|verify|maintenance|install)-/.test(kind)) return 'backup';
	return null;
}
