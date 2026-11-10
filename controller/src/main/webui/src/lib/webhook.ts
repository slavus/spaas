import { t } from '#lib/i18n/t.ts';

/** Adresa webhooka za push u repo (GitHub, Gitea, GitLab), na adresi s koje je otvoren GUI. */
export function webhookUrl(origin: string): string {
	return `${origin.replace(/\/+$/, '')}/api/webhook/git`;
}

const KNOWN = ['accepted', 'rejected', 'rateLimited'];

/** Ishod zadnje isporuke na hrvatskom; nepoznat ishod vraća se kakav jest. */
export function deliveryLabel(result: string): string {
	return KNOWN.includes(result) ? t(`webhook.ishod.${result}`) : result;
}
