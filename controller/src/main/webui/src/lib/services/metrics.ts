import type { ServiceMetricsView } from '../metrics';

/** Trenutna potrošnja compose kontejnera: zbroj replika; limiti po replici iz composea (jezgre, bajtovi). */
export interface Usage {
	cpu: number | null;
	mem: number | null;
	cpuLimit: number | null;
	memLimit: number | null;
}

const sum = (xs: (number | null)[]): number | null =>
	xs.reduce<number | null>((a, x) => (x == null ? a : (a ?? 0) + x), null);

/**
 * Potrošnja compose kontejnera `container` iz metrika servisa (replike se zbrajaju, pa i njihovi limiti); null kad
 * kontejnera nema u metrikama.
 */
export function containerUsage(view: ServiceMetricsView | null, container: string): Usage | null {
	const rows = (view?.containers ?? []).filter((c) => c.container === container);
	if (rows.length === 0) return null;
	const lim = <T,>(xs: (T | null)[]) => (xs.every((x) => x != null) ? xs : null);
	const cpuL = lim(rows.map((r) => r.cpuLimit));
	const memL = lim(rows.map((r) => r.memLimit));
	return {
		cpu: sum(rows.map((r) => r.cpu)),
		mem: sum(rows.map((r) => r.mem)),
		cpuLimit: cpuL ? sum(cpuL) : null,
		memLimit: memL ? sum(memL) : null
	};
}

/** Zbroj limita svih kontejnera servisa; null čim jedan kontejner nema limit (postotak od limita ne bi vrijedio). */
export function serviceLimits(view: ServiceMetricsView | null): { cpu: number | null; mem: number | null } {
	const rows = view?.containers ?? [];
	if (rows.length === 0) return { cpu: null, mem: null };
	const all = (xs: (number | null)[]) => (xs.every((x) => x != null) ? sum(xs) : null);
	return { cpu: all(rows.map((r) => r.cpuLimit)), mem: all(rows.map((r) => r.memLimit)) };
}
