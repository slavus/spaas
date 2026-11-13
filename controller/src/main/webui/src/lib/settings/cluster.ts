import type {
	ClusterSettingsRequest,
	ClusterSettingsView,
	DnsProvider,
	DnsSettingsRequest,
	RemoteChangeRequest,
	RemoteProbe
} from '#lib/api.ts';

/** Opće postavke klastera (mockup `setCluster`): bazna domena, ACME e-mail, zadani jezik. */
export interface GeneralForm {
	baseDomain: string;
	acmeEmail: string;
	defaultLanguage: string;
}

export function generalForm(v: ClusterSettingsView): GeneralForm {
	return {
		baseDomain: v.baseDomain,
		acmeEmail: v.acmeEmail,
		defaultLanguage: v.defaultLanguage
	};
}

/** Tijelo `PUT /api/cluster/settings`: domena malim slovima, bez razmaka na rubovima. */
export function generalRequest(v: ClusterSettingsView, f: GeneralForm): ClusterSettingsRequest {
	return {
		expectedHead: v.head,
		baseDomain: f.baseDomain.trim().toLowerCase(),
		acmeEmail: f.acmeEmail.trim(),
		defaultLanguage: f.defaultLanguage
	};
}

export function generalDirty(v: ClusterSettingsView, f: GeneralForm): boolean {
	const r = generalRequest(v, f);
	return r.baseDomain !== v.baseDomain || r.acmeEmail !== v.acmeEmail || r.defaultLanguage !== v.defaultLanguage;
}

/** Promjena bazne domene: GUI upozorava (adresa kontrolera i domene servisa) prije spremanja. */
export function baseDomainChanged(v: ClusterSettingsView, f: GeneralForm): boolean {
	return generalRequest(v, f).baseDomain !== v.baseDomain;
}

/**
 * Polje varijable DNS providera: `set` znači da je vrijednost već na edgeu (samo za trenutni provider); vrijednost se
 * nikad ne dohvaća, pa je `value` uvijek ono što korisnik upravo upisuje.
 */
export interface DnsField {
	key: string;
	set: boolean;
	value: string;
}

export function dnsProvider(v: ClusterSettingsView, id: string): DnsProvider | null {
	return v.dnsProviders.find((p) => p.id === id) ?? null;
}

export function dnsFields(v: ClusterSettingsView, id: string, values: Record<string, string>): DnsField[] {
	const p = dnsProvider(v, id);
	if (!p) return [];
	const set = v.dnsTokenSet === true && v.dnsProvider === id;
	return p.envKeys.map((key) => ({ key, set, value: values[key] ?? '' }));
}

/** Sve varijable providera su upisane (kontroler traži sve; postojeće vrijednosti se ne čitaju natrag). */
export function dnsComplete(v: ClusterSettingsView, id: string, values: Record<string, string>): boolean {
	const fields = dnsFields(v, id, values);
	return fields.length > 0 && fields.every((f) => f.value.trim() !== '');
}

/** Tijelo `PUT /api/cluster/settings/dns`: samo varijable odabranog providera. */
export function dnsRequest(v: ClusterSettingsView, id: string, values: Record<string, string>): DnsSettingsRequest {
	const out: Record<string, string> = {};
	for (const f of dnsFields(v, id, values)) out[f.key] = f.value.trim();
	return { expectedHead: v.head, provider: id, values: out };
}

/** Provider traži noviji Caddy (plugin od taga `since`) nego što edge pokreće. */
export function dnsNeedsCaddyUpgrade(v: ClusterSettingsView, id: string): boolean {
	const p = dnsProvider(v, id);
	if (!p || !p.since) return false;
	return !imageAtLeast(v.caddyImage, p.since);
}

function imageAtLeast(image: string | null, since: string): boolean {
	// spaas/caddy (lokalno ime) ili <registry>/spaas-caddy (CaddyCompose.NAME u kontroleru)
	const m = image?.match(/^(?:[^\s/]+\/)*spaas[/-]caddy:v?(\d+)\.(\d+)(?:\.(\d+))?$/);
	if (!m) return false;
	const v = [Number(m[1]), Number(m[2]), Number(m[3] ?? 0)];
	const s = since.split('.').map(Number);
	for (let i = 0; i < 3; i++) if (v[i] !== s[i]) return v[i] > s[i];
	return true;
}

/** Runtime kontejnera: zasad samo Docker; Podman i k3s su najavljeni („kasnije“). */
export const RUNTIMES: readonly {
	id: string;
	label: string;
	enabled: boolean;
}[] = [
	{ id: 'docker', label: 'Docker', enabled: true },
	{ id: 'podman', label: 'Podman', enabled: false },
	{ id: 'k3s', label: 'k3s', enabled: false }
];

/** Dijalog promjene git remotea: provjera (host ključ i stanje), potvrda otiska, pa promjena. */
export interface GitChange {
	url: string;
	probe: (RemoteProbe & { url: string }) | null;
	/** korisnik je usporedio otisak s onim koji objavljuje git poslužitelj */
	confirmed: boolean;
}

/** Je li remote spreman za promjenu: provjeren za ovu adresu, dostupan, prazan ili s trenutnim commitom, otisak potvrđen. */
export function gitChangeReady(c: GitChange): boolean {
	const p = c.probe;
	if (!p || p.url !== c.url.trim()) return false;
	if (!p.reachable || !(p.empty || p.containsHead || p.behind)) return false;
	return p.hostKey === null || c.confirmed;
}

export function remoteRequest(v: ClusterSettingsView, c: GitChange): RemoteChangeRequest {
	return {
		url: c.url.trim(),
		hostKey: c.probe?.hostKey ?? null,
		expectedHead: v.head
	};
}
