import { t } from '#lib/i18n/t.ts';

/**
 * Adresa webhooka za push u repo (GitHub, Gitea, GitLab): javni host kontrolera `spaas.<bazna domena>` iz
 * Caddyfilea; bez bazne domene adresa s koje je otvoren GUI.
 */
export function webhookUrl(baseDomain: string | null | undefined, origin: string): string {
	const base = baseDomain?.trim().replace(/^\.+|\.+$/g, '');
	const root = base ? `https://spaas.${base}` : origin.replace(/\/+$/, '');
	return `${root}/api/webhook/git`;
}

const KNOWN = ['accepted', 'coalesced', 'rejected'];

/** Ishod isporuke na hrvatskom; nepoznat ishod vraća se kakav jest. */
export function deliveryLabel(result: string): string {
	return KNOWN.includes(result) ? t(`webhook.ishod.${result}`) : result;
}
