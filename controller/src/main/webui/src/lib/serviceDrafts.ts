import type { EnvEntry, ServiceDetail } from './api';
import { t } from './i18n/t';

/** Redak .env forme; za postojeću tajnu prazna vrijednost znači "bez promjene". */
export interface EnvRow {
	key: string;
	value: string;
	secret: boolean;
	existing: boolean;
}

/** Nacrti kartica Compose i .env; spremanje jedne kartice ne dira nacrt druge. */
export interface Drafts {
	compose: string;
	composeMessage: string;
	envRows: EnvRow[];
	envMessage: string;
}

export type DraftKind = 'compose' | 'env';

const SECRET_KEY = /PASS|SECRET|KEY|TOKEN/i;

function composePart(d: ServiceDetail): Pick<Drafts, 'compose' | 'composeMessage'> {
	return { compose: d.compose, composeMessage: t('servis.porukaZadana', { ime: d.spec.name }) };
}

function envPart(d: ServiceDetail): Pick<Drafts, 'envRows' | 'envMessage'> {
	return {
		envRows: d.env.map((e) => ({ key: e.key, value: e.value ?? '', secret: e.secret, existing: true })),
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

/** Postojeća tajna s praznim poljem šalje se kao null (zadrži staru); nov ključ je tajna po imenu. */
export function envForSave(rows: EnvRow[]): EnvEntry[] {
	return rows
		.filter((r) => r.key.trim() !== '')
		.map((r) => {
			const secret = r.existing ? r.secret : SECRET_KEY.test(r.key);
			const keep = secret && r.existing && r.value === '';
			return { key: r.key.trim(), value: keep ? null : r.value, secret };
		});
}
