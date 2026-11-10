import type { CaddyBlock, CaddyBlockKind, RouteSaved } from '#lib/api.ts';
import { short } from '#lib/format.ts';
import { t } from '#lib/i18n/t.ts';

/** Oznaka vrste bloka ručnog dijela Caddyfilea. */
export function kindLabel(kind: CaddyBlockKind): string {
	return t(`caddy.vrsta.${kind}`);
}

/** Naslov bloka: adrese stranice ili ime snippeta, inače prva linija (import, komentar). */
export function blockTitle(b: CaddyBlock): string {
	if (b.addresses.length > 0) return b.addresses.join(', ');
	const first = b.text.split('\n', 1)[0].trim();
	return first.length > 80 ? `${first.slice(0, 79)}…` : first;
}

/**
 * Prijedlog imena vanjske rute iz domene: prva labela, mala slova, crtice umjesto ostalog (pravila imena servisa:
 * 2–31 znak, slovo ili broj na rubovima).
 */
export function routeName(domain: string | null | undefined): string {
	const label = (domain ?? '').trim().toLowerCase().split('.')[0] ?? '';
	const name = label
		.replace(/[^a-z0-9-]+/g, '-')
		.replace(/-+/g, '-')
		.slice(0, 31)
		.replace(/^-+|-+$/g, '');
	return name.length >= 2 ? name : '';
}

/** Ishod spremanja: bez promjene, spremljeno i primijenjeno, ili spremljeno uz grešku primjene. */
export function savedMessage(r: Pick<RouteSaved, 'applied' | 'applyError'> & { commit: string | null }): string {
	if (!r.commit) return t('caddy.bezPromjene');
	if (r.applied) return t('caddy.spremljeno', { commit: short(r.commit) });
	return t('caddy.spremljenoNijePrimijenjeno', { commit: short(r.commit), greska: r.applyError ?? '' });
}

/** Koje pretvorbe blok nudi: ruta uvijek uz uspješnu analizu, servis samo kad mu upstream odgovara. */
export function conversions(b: CaddyBlock): { route: boolean; service: boolean } {
	const ok = b.kind === 'SITE' && b.conversion.ok;
	return { route: ok, service: ok && b.conversion.services.length > 0 };
}
