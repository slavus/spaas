import type { MoveCandidate } from '../api';
import { t } from '../i18n/t';

/** Upozorenja kandidata koja ne priječe premještanje (kao ServiceMove.SOFT_WARNINGS). */
export const SOFT_WARNINGS = ['LOW_RAM', 'NODE_CORDONED'];

/** GB s jednom decimalom i decimalnim zarezom (npr. 2,9). */
export function gb(mb: number): string {
	return (Math.round((mb / 1024) * 10) / 10).toFixed(1).replace('.', ',');
}

/** Podaci u GB (bajtovi, decimalno kao du). */
export function dataGb(bytes: number): string {
	return (Math.round((bytes / 1e9) * 10) / 10).toFixed(1).replace('.', ',');
}

/** Upozorenja koja priječe premještanje na taj node. */
export function blocking(c: MoveCandidate): string[] {
	return (c.warnings ?? []).filter((w) => !SOFT_WARNINGS.includes(w.code)).map((w) => w.message);
}

/** Tekst opcije: „<node>, slobodno N G RAM“ uz „ne stane“ kad limiti servisa ne stanu. */
export function candidateLabel(c: MoveCandidate): string {
	const base =
		c.availableMb != null
			? t('servisPremjestanje.kandidat', { node: c.node, gb: gb(c.availableMb) })
			: t('servisPremjestanje.kandidatNepoznat', { node: c.node });
	const extra = [
		...(c.fits ? [] : [t('servisPremjestanje.neStane')]),
		...(blocking(c).length > 0 ? [t('servisPremjestanje.nijeMoguce')] : [])
	];
	return extra.length > 0 ? `${base} (${extra.join(', ')})` : base;
}

/** Zastoj u minutama, najmanje 1; null kad nije procijenjen. */
export function downtimeMinutes(seconds: number | null | undefined): number | null {
	return seconds == null ? null : Math.max(1, Math.round(seconds / 60));
}
