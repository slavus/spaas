import type { CommitInfo, Drift } from '#lib/api.ts';
import { when } from '#lib/format.ts';
import { t } from '#lib/i18n/t.ts';

/** „backup <vrijeme> prije promjene“ za commit uz koji je snimka (mockup `c.bk`); null kad snimke nema. */
export function backupLabel(c: Pick<CommitInfo, 'backupTs'>): string | null {
	return c.backupTs ? t('povijest.backupPrije', { kad: when(c.backupTs) }) : null;
}

/** Commit servisa sa snimkom prije promjene: nudi se „Vrati na stanje prije“. */
export function canRollback(c: Pick<CommitInfo, 'backupTs' | 'service'>): boolean {
	return !!c.backupTs && !!c.service;
}

/** Oznaka izvora commita; nepoznato (i commit bez traileru) je git push. */
export function sourceLabel(source: string): string {
	switch (source) {
		case 'gui':
			return t('povijest.izvorGui');
		case 'drift':
			return t('povijest.izvorDrift');
		case 'job':
			return t('povijest.izvorJob');
		default:
			return t('povijest.izvorPush');
	}
}

/** Naslov drifta po vrsti: „demo: ručna izmjena na edge“, „Caddyfile na edge promijenjen ručno“, „node x odstupa…“. */
export function driftTitle(d: Pick<Drift, 'kind' | 'subject' | 'node'>): string {
	switch (d.kind) {
		case 'caddy':
			return t('povijest.driftCaddy', { node: d.node || d.subject });
		case 'node':
			return t('povijest.driftNode', { node: d.subject });
		default:
			return t('povijest.drift', { servis: d.subject, node: d.node });
	}
}

/** Ključ drifta (i vrijednost `?drift=` u adresi Povijesti): `<vrsta>/<predmet>`. */
export function driftKey(d: Pick<Drift, 'kind' | 'subject'>): string {
	return `${d.kind}/${d.subject}`;
}

/** `?drift=` iz adrese: `<vrsta>/<predmet>` ili samo ime servisa (stare poveznice). */
export function parseDriftKey(value: string): string {
	return value.includes('/') ? value : `service/${value}`;
}

/** Potvrda pregazivanja: za servis kao dosad, za Caddy i node s naslovom drifta. */
export function overwriteQuestion(d: Pick<Drift, 'kind' | 'subject' | 'node'>): string {
	return d.kind === 'service'
		? t('povijest.pregaziPotvrda', { servis: d.subject, node: d.node })
		: t('povijest.pregaziPotvrdaOpce', { naslov: driftTitle(d) });
}

/** Tajni ključevi iz odjeljka .env diffa (redovi `~ KLJUČ (tajna)`), za napomenu uz kvačicu. */
export function secretKeys(diff: string): string[] {
	const out: string[] = [];
	let inEnv = false;
	for (const line of diff.split('\n')) {
		const section = /^=== (.+) ===$/.exec(line);
		if (section) {
			inEnv = section[1] === '.env';
			continue;
		}
		const m = /^[~+-] (\S+) \(tajna\)/.exec(line);
		if (inEnv && m) out.push(m[1]);
	}
	return out;
}

/** Odjeljak .env diffa kaže da .env na nodeu nedostaje (prihvaćanje bi obrisalo vrijednosti iz gita). */
export function envMissingOnNode(diff: string): boolean {
	return /(^|\n)=== \.env ===\ndatoteka nedostaje na nodeu(\n|$)/.test(diff);
}

/**
 * Razlog zašto vrsta drifta nema akcija u Povijesti; null za poznate vrste (servis, Caddy, node). Razlog s kontrolera
 * (`acceptBlocked`) ima prednost.
 */
export function driftActionsBlocked(d: Pick<Drift, 'kind'>): string | null {
	return d.kind === 'service' || d.kind === 'caddy' || d.kind === 'node' ? null : t('povijest.vrstaBezAkcija');
}

/** Poruka nakon pregazivanja drifta noda: posao (vodi na njega) ili napomena preuzetog servera. */
export function nodeOverwriteInfo(r: { jobId?: string; note?: string } | null | undefined): string {
	if (r?.jobId) return t('povijest.pregazenoNodePosao');
	return r?.note ?? t('povijest.pregazenoNode');
}
