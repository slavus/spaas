import type { EnvEntry, ServiceDetail } from './api';
import { t } from './i18n/t';
import { envRowsFrom, type EnvRow } from './services/env';

export type { EnvRow } from './services/env';

/** Nacrti kartica Compose i .env; spremanje jedne kartice ne dira nacrt druge. */
export interface Drafts {
	compose: string;
	composeMessage: string;
	envRows: EnvRow[];
	/** komentari iza zadnje varijable .env-a */
	envFooter: string | null;
	envMessage: string;
}

export type DraftKind = 'compose' | 'env';

function composePart(d: ServiceDetail): Pick<Drafts, 'compose' | 'composeMessage'> {
	return { compose: d.compose, composeMessage: t('servis.porukaZadana', { ime: d.spec.name }) };
}

function envPart(d: ServiceDetail): Pick<Drafts, 'envRows' | 'envFooter' | 'envMessage'> {
	return {
		envRows: envRowsFrom(d.env),
		envFooter: d.envFooter ?? null,
		envMessage: t('servis.porukaEnv', { ime: d.spec.name })
	};
}

export function initialDrafts(d: ServiceDetail): Drafts {
	return { ...composePart(d), ...envPart(d) };
}

/** Nakon uspješnog spremanja osvježava se samo nacrt spremljene kartice. */
export function afterSave(drafts: Drafts, fresh: ServiceDetail, saved: DraftKind): Drafts {
	return saved === 'compose' ? { ...drafts, ...composePart(fresh) } : { ...drafts, ...envPart(fresh) };
}

/**
 * Skrivena tajna s praznim poljem šalje se kao null (zadrži staru). Oznaka tajne je ručna (zadana iz imena kad se
 * redak doda), a komentari idu uz varijablu; maskirane komentare kontroler vraća u izvorni oblik.
 */
export function envForSave(rows: EnvRow[]): EnvEntry[] {
	return rows
		.filter((r) => r.key.trim() !== '')
		.map((r) => ({
			key: r.key.trim(),
			value: r.hidden && r.value === '' && !r.cleared ? null : r.value,
			secret: r.secret,
			comment: r.comment
		}));
}
