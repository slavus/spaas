import type { ContainerInfo, NodeSummary, ServiceSummary } from '#lib/api.ts';

/** Uloga kontejnera u topologiji (boja): izvedena iz strategije backupa i izloženosti. */
export type Role = 'app' | 'db' | 'cache' | 'worker';

export function role(c: ContainerInfo, exposed: string | null | undefined): Role {
	const s = c.backup ?? c.detected ?? 'none';
	if (s === 'postgres' || s === 'mariadb' || s === 'sqlite') return 'db';
	if (s === 'redis') return 'cache';
	if (c.name === exposed || s === 'files') return 'app';
	return 'worker';
}

export type Filter = 'all' | 'exposed' | 'attention';

/** Servis treba pažnju: drift, neuspjela primjena ili upozorenja backupa. */
export function needsAttention(s: ServiceSummary): boolean {
	return s.state !== 'ok' || (s.attention?.length ?? 0) > 0;
}

export function visible(s: ServiceSummary, f: Filter): boolean {
	if (f === 'exposed') return !!s.domain;
	if (f === 'attention') return needsAttention(s);
	return true;
}

export interface NodeView {
	node: NodeSummary;
	services: ServiceSummary[];
}

/**
 * Nodeovi s barem jednim vidljivim servisom (edge prvi, ostali po imenu) i nodeovi bez vidljivih servisa
 * (prikazuju se skupljeni u jedan red, spec 17).
 */
export function layout(
	nodes: NodeSummary[],
	services: ServiceSummary[],
	f: Filter
): { used: NodeView[]; empty: NodeSummary[] } {
	const byNode = new Map<string, ServiceSummary[]>();
	for (const s of services) {
		if (!visible(s, f)) continue;
		const list = byNode.get(s.node) ?? [];
		list.push(s);
		byNode.set(s.node, list);
	}
	const sorted = [...nodes].sort((a, b) => Number(b.edge) - Number(a.edge) || a.name.localeCompare(b.name));
	const used: NodeView[] = [];
	const empty: NodeSummary[] = [];
	for (const n of sorted) {
		const list = byNode.get(n.name);
		if (list?.length) used.push({ node: n, services: [...list].sort((a, b) => a.name.localeCompare(b.name)) });
		else empty.push(n);
	}
	return { used, empty };
}
