import type { WizardWarning } from '../api';

/** Isto pravilo kao ServiceName na kontroleru. */
export const SERVICE_NAME = /^[a-z0-9][a-z0-9-]{1,30}$/;

/** Problem s imenom novog servisa prije slanja: neispravno ime ili servis s tim imenom već postoji. */
export function nameProblem(name: string, existing: string[]): 'format' | 'duplicate' | null {
	const n = name.trim();
	if (n === '') return null;
	if (!SERVICE_NAME.test(n)) return 'format';
	return existing.includes(n) ? 'duplicate' : null;
}

/**
 * Upozorenja pregleda koja priječe stvaranje; nacrt predloška prestaje blokirati kad je „koristi nacrt“ potvrđen
 * (kontroler ga tada prihvaća).
 */
export function blockingWarnings(warnings: WizardWarning[], allowDraft: boolean): WizardWarning[] {
	return warnings.filter((w) => w.blocking && !(allowDraft && w.code === 'TEMPLATE_DRAFT'));
}
