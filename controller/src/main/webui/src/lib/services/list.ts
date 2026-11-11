import type { ContainerInfo, ServiceSummary } from '#lib/api.ts';
import { needsAttention, role } from '#lib/topology.ts';

export type StateFilter = '' | 'attention' | 'internal' | 'stopped' | 'backupFailed' | 'upgrade';

export const STATE_FILTERS: StateFilter[] = ['attention', 'internal', 'stopped', 'backupFailed', 'upgrade'];

/** Filter stanja iz adrese (`?filter=upgrade`, npr. s Pregleda); nepoznata vrijednost je prazan filter. */
export function stateFilterFrom(value: string | null): StateFilter {
	return STATE_FILTERS.find((f) => f === value) ?? '';
}

export interface ServiceFilter {
	node: string;
	state: StateFilter;
	q: string;
	/** tim (`labels.tim`); prazno: svi */
	team: string;
}

export const emptyFilter = (): ServiceFilter => ({ node: '', state: '', q: '', team: '' });

export const isFiltered = (f: ServiceFilter): boolean => !!(f.node || f.state || f.q.trim() || f.team);

/** Tim servisa iz oznake `tim`; null kad ga nema. */
export const teamOf = (s: ServiceSummary): string | null => s.labels?.tim ?? null;

/**
 * Nijedan kontejner ne radi (poznato iz predmemorije stanja; bez podatka servis se ne smatra zaustavljenim).
 * Samo commitan servis („nije primijenjen“) nije zaustavljen: na nodeu ga možda još nikad nije ni bilo.
 */
export function isStopped(s: ServiceSummary): boolean {
	return s.state !== 'not-applied' && !!s.running && s.running.up === 0;
}

/** Stanje za stupac i LED: što je najvažnije za admina (greška i posao u tijeku ispred zaustavljenosti). */
export type StateKey =
	| 'not-applied'
	| 'apply-failed'
	| 'drift'
	| 'backup-running'
	| 'backup-failed'
	| 'stopped'
	| 'degraded'
	| 'ok';

export function stateKey(s: ServiceSummary): StateKey {
	if (s.state === 'not-applied') return 'not-applied';
	if (s.state === 'apply-failed') return 'apply-failed';
	if (s.state === 'drift') return 'drift';
	if (s.backupState === 'running') return 'backup-running';
	if (s.backupState === 'failed') return 'backup-failed';
	if (isStopped(s)) return 'stopped';
	if (s.running && s.running.up < s.running.total) return 'degraded';
	return 'ok';
}

function matchesState(s: ServiceSummary, st: StateFilter): boolean {
	switch (st) {
		case 'attention':
			return needsAttention(s);
		case 'internal':
			return !s.domain;
		case 'stopped':
			return isStopped(s);
		case 'backupFailed':
			return s.backupState === 'failed';
		case 'upgrade':
			return !!s.upgrade;
		default:
			return true;
	}
}

/** Pretraga bez obzira na velika slova: ime, image bilo kojeg kontejnera i domena. */
export function matchesQuery(s: ServiceSummary, q: string): boolean {
	const needle = q.trim().toLowerCase();
	if (!needle) return true;
	const hay = [s.name, s.domain ?? '', ...s.containers.map((c) => c.image)];
	return hay.some((h) => h.toLowerCase().includes(needle));
}

/** Svi filteri vrijede istodobno (I). */
export function filterServices(list: ServiceSummary[], f: ServiceFilter): ServiceSummary[] {
	return list.filter(
		(s) =>
			(!f.node || s.node === f.node) &&
			(!f.team || teamOf(s) === f.team) &&
			matchesState(s, f.state) &&
			matchesQuery(s, f.q)
	);
}

export const nodesOf = (list: ServiceSummary[]): string[] => [...new Set(list.map((s) => s.node))].sort();

export const teamsOf = (list: ServiceSummary[]): string[] =>
	[...new Set(list.map(teamOf).filter((x): x is string => !!x))].sort();

/** Naziv kontejnera u stupcu: baze s vrstom, npr. `db (postgres)`. */
export function containerLabel(c: ContainerInfo, exposed: string | null | undefined): string {
	return role(c, exposed) === 'db' ? `${c.name} (${c.backup ?? c.detected})` : c.name;
}
