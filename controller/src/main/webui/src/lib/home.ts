import type { Drift, NodeSummary, ServiceSummary } from './api';
import type { AttentionItem } from './metrics';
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

export interface HomeAttention {
	/**
	 * service: pažnja servisa (backup, nadogradnja, Postgres, stari direktoriji, premještanje); cluster: pažnja
	 * klastera (breakglass, LDAP, obavijesti, postavke nadzora)
	 */
	kind: 'drift' | 'failed' | 'service' | 'node' | 'cluster' | 'upgrade';
	/** stabilan ključ s poslužitelja (za `#each`) */
	key: string;
	/** servis ili node na koji se stavka odnosi (prazno za klaster i zbirnu stavku nadogradnji) */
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

/** Kartica Postavki na kojoj se rješava pažnja klastera. */
function clusterHref(kind: string): string {
	if (kind === 'notify-failed' || kind === 'monitoring-invalid') return '/settings/monitoring';
	// prebacivanje mreže stalo ili prekinuto: Nastavi / Vrati u Postavke → Klaster → Mreža
	if (kind.startsWith('network-switch-')) return '/settings/cluster';
	// stanje nadzora (kardinalnost, disk baze metrika na kontroleru): popis nodeova
	if (kind.startsWith('metrics-')) return '/nodes';
	if (kind.startsWith('ldap') || kind.startsWith('user-keys')) return '/settings/ldap';
	if (kind.startsWith('breakglass')) return '/settings/users';
	// backup kontrolera (baza i ključevi): kartica u Postavke → Backup
	if (kind.startsWith('controller-backup-')) return '/settings/backup';
	return '/settings';
}

/**
 * Stavke „treba pažnju“ s poslužitelja (`GET /api/attention`, već filtrirane po pravima i poredane) s poveznicom
 * na mjesto gdje se rješavaju: drift na povijest, servis na karticu po vrsti, node na detalj noda, nadogradnje na
 * filtrirani popis servisa.
 */
export function fromServer(items: AttentionItem[]): HomeAttention[] {
	return items.map((i): HomeAttention => {
		const base = { key: i.key, subject: i.subject ?? '', severity: i.severity };
		switch (i.source) {
			case 'drift': {
				const driftKind = (i.driftKind ?? 'service') as Drift['kind'];
				return {
					...base,
					kind: 'drift',
					text: null,
					node: i.node ?? undefined,
					driftKind,
					href: `/history?drift=${driftKind}/${encodeURIComponent(i.subject)}`
				};
			}
			case 'apply':
				return { ...base, kind: 'failed', text: null, href: `/services/${i.subject}` };
			case 'service': {
				// vrsta pažnje vodi na karticu na kojoj se rješava (Nadogradnja, Postavke, Backup)
				const tab = attentionTab(i.kind);
				return { ...base, kind: 'service', text: i.message, href: `/services/${i.subject}${tab ? `?tab=${tab}` : ''}` };
			}
			case 'node':
				return { ...base, kind: 'node', text: i.message, href: `/nodes/${i.subject}` };
			case 'upgrade':
				return { ...base, kind: 'upgrade', text: i.message, href: '/services?filter=upgrade' };
			default:
				return { ...base, kind: 'cluster', text: i.message, href: clusterHref(i.kind) };
		}
	});
}
