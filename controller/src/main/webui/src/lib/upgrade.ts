import type { ServiceSummary, UpgradeHint } from './api';
import { t } from './i18n/t';

/** Tag skraćen kao u mockupu: dulji od 20 znakova postaje 18 znakova i „…“. */
export const shortTag = (tag: string): string => (tag.length > 20 ? `${tag.slice(0, 18)}…` : tag);

/** Oznaka u stupcu stanja i na detalju, npr. „17-alpine dostupan“. */
export function upgradeLabel(hint: UpgradeHint): string {
	return t('nadogradnja.dostupan', { tag: shortTag(hint.tag) });
}

export const hasUpgrade = (s: ServiceSummary): boolean => !!s.upgrade;
