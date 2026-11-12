import type { ContainerInfo, NodeSummary, ServiceSummary } from '#lib/api.ts';
import type { AttentionItem, NodeLoad } from '#lib/metrics.ts';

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

/** Pragovi noda (Task 5): CPU, RAM i disk. */
const THRESHOLD_KINDS = new Set(['node-cpu', 'node-mem', 'node-disk']);

/**
 * Okvir noda u topologiji: crven kad je node nedostupan ili ima stavku pažnje težine error (prag ili
 * `node-unreachable`), narančast za prag s upozorenjem; inače null.
 */
export function nodeAlert(load: NodeLoad | undefined, items: AttentionItem[], name = load?.node): 'err' | 'warn' | null {
	if (load?.state === 'unreachable') return 'err';
	const own = items.filter((i) => i.source === 'node' && i.subject === name);
	if (own.some((i) => i.severity === 'error' && (THRESHOLD_KINDS.has(i.kind) || i.kind === 'node-unreachable')))
		return 'err';
	if (own.some((i) => i.severity === 'warn' && THRESHOLD_KINDS.has(i.kind))) return 'warn';
	return null;
}

/**
 * Nodeovi s barem jednim vidljivim servisom (edge prvi, ostali po imenu) i nodeovi bez vidljivih servisa
 * (prikazuju se skupljeni u jedan red, spec 17). Uz filter „treba pažnju“ i nodeovi iz `alerted` (crveni ili
 * narančasti okvir), i bez servisa koji trebaju pažnju.
 */
export function layout(
	nodes: NodeSummary[],
	services: ServiceSummary[],
	f: Filter,
	alerted: Set<string> = new Set()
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
		if (list?.length || (f === 'attention' && alerted.has(n.name)))
			used.push({ node: n, services: [...(list ?? [])].sort((a, b) => a.name.localeCompare(b.name)) });
		else empty.push(n);
	}
	return { used, empty };
}
