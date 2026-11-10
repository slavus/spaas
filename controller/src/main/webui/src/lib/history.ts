import { t } from '#lib/i18n/t.ts';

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
