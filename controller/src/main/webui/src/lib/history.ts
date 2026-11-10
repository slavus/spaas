import type { CommitInfo } from '#lib/api.ts';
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
