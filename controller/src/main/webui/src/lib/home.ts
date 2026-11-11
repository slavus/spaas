import type { Drift, Issue, NodeSummary, ServiceSummary } from './api';
import { t, tn } from './i18n/t';
import { attentionTab } from './upgrade';

export interface ClusterSummary {
	nodes: number;
	services: number;
	containers: number;
	/** broj stavki „treba pažnju“ iz svih izvora */
	attention: number;
	/** RAM u MB zbrojen samo preko nodeova s poznatom memorijom (nedostupni nodeovi se ne računaju) */
	ramUsedMb: number;
	ramTotalMb: number;
	/** koliko je nodeova ušlo u zbroj RAM-a */
	ramNodes: number;
}

export function clusterSummary(nodes: NodeSummary[], services: ServiceSummary[], attention: number): ClusterSummary {
	const known = nodes.filter((n) => n.memTotalMb != null && n.memAvailableMb != null);
	return {
		nodes: nodes.length,
		services: services.length,
		containers: services.reduce((a, s) => a + s.containers.length, 0),
		attention,
		ramUsedMb: known.reduce((a, n) => a + (n.memTotalMb! - n.memAvailableMb!), 0),
		ramTotalMb: known.reduce((a, n) => a + n.memTotalMb!, 0),
		ramNodes: known.length
	};
}

export interface AttentionItem {
	/** service: pažnja servisa (backup, nadogradnja, Postgres, stari direktoriji, premještanje) */
	kind: 'drift' | 'failed' | 'service' | 'node' | 'upgrade';
	/** servis ili node na koji se stavka odnosi (prazno za zbirnu stavku nadogradnji) */
	subject: string;
	/** tekst upozorenja; null za drift i neuspjelu primjenu (tekst je prijevod po vrsti) */
	text: string | null;
	/** node na kojem je drift (samo za vrstu drift) */
	node?: string;
	/** vrsta drifta (samo za vrstu drift): servis, Caddyfile edgea ili node */
	driftKind?: Drift['kind'];
	severity: 'info' | 'warn' | 'error';
	href: string;
}

/**
 * Sve što treba pažnju, redom: drift, neuspjela primjena, upozorenja backupa po servisu, stavke nodeova (Task 8) i
 * na kraju jedna zbirna stavka „N servisa ima noviju verziju“ (info, vodi na filtrirani popis).
 * Servis s driftom ili neuspjelom primjenom i dalje navodi svoja upozorenja backupa.
 */
export function attentionItems(
	drifts: Drift[],
	services: ServiceSummary[],
	nodeIssues: Record<string, Issue[]>
): AttentionItem[] {
	const severity = (s: string): AttentionItem['severity'] => (s === 'error' || s === 'warn' ? s : 'info');
	// isti skup kao filter ?filter=upgrade, da broj odgovara popisu
	const upgrades = services.filter((s) => !!s.upgrade).length;
	// drift noda već navodi odstupanje od profila: bez iste stavke još jednom iz pažnje noda
	const nodeDrifts = new Set(drifts.filter((d) => d.kind === 'node').map((d) => d.subject));
	return [
		...drifts.map(
			(d): AttentionItem => ({
				kind: 'drift',
				// Caddy: edge na kojem je Caddyfile; servis i node: sam predmet
				subject: d.kind === 'caddy' ? d.node || d.subject : d.subject,
				text: null,
				node: d.node,
				driftKind: d.kind,
				severity: 'warn',
				href: `/history?drift=${d.kind}/${encodeURIComponent(d.subject)}`
			})
		),
		...services
			.filter((s) => s.state === 'apply-failed')
			.map(
				(s): AttentionItem => ({
					kind: 'failed',
					subject: s.name,
					text: null,
					severity: 'error',
					href: `/services/${s.name}`
				})
			),
		...services.flatMap((s) =>
			(s.attention ?? []).map((a): AttentionItem => {
				// vrsta pažnje vodi na karticu na kojoj se rješava (Nadogradnja, Postavke, Backup)
				const tab = attentionTab(a.kind);
				return {
					kind: 'service',
					subject: s.name,
					text: a.message,
					severity: severity(a.severity),
					href: `/services/${s.name}${tab ? `?tab=${tab}` : ''}`
				};
			})
		),
		...Object.entries(nodeIssues)
			.sort(([a], [b]) => a.localeCompare(b))
			.flatMap(([node, issues]) =>
				issues.filter((i) => !(i.kind === 'profile-drift' && nodeDrifts.has(node))).map(
					(i): AttentionItem => ({
						kind: 'node',
						subject: node,
						text: i.message,
						severity: severity(i.severity),
						href: `/nodes/${node}`
					})
				)
			),
		...(upgrades > 0
			? [
					{
						kind: 'upgrade',
						subject: '',
						text: tn('pregled.nadogradnje', upgrades),
						severity: 'info',
						href: '/services?filter=upgrade'
					} satisfies AttentionItem
				]
			: [])
	];
}
