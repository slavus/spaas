import type { Drift, UserGrant } from './api';
import { t } from './i18n/t';

/**
 * Prijavljeni korisnik i njegova efektivna prava iz `GET /api/auth/me` (u načinu „prikaži kao“ prava gledanog
 * korisnika). Skrivanje u GUI-ju je samo za udobnost: svaki endpoint prava provjerava na poslužitelju.
 */
export interface Me {
	username: string;
	displayName: string | null;
	/** local | ldap */
	source: string;
	/** lokalni račun ima upisan TOTP */
	mfa: boolean;
	/** „prikaži kao“: ime gledanog korisnika; null izvan tog načina */
	viewAs: string | null;
	/** prava s opsegom cijeli klaster */
	cluster: string[];
	/** vidljivi servisi (sa `svc.view`) i prava na njima */
	services: Record<string, string[]>;
	/** prava koja vrijede na barem jednom servisu ili opsegu (npr. `svc.create` na oznaci tima) */
	anyService: string[];
	/** timovi (opseg `label:tim=…`) u kojima smije kreirati servis; uz `svc.create` na klasteru bilo koji */
	createTeams?: string[];
	/** razlog zbog kojeg je `cluster/rbac.yml` neispravan (točan samo za breakglass); null kad je ispravan */
	rbacInvalid: string | null;
	/** jezik sučelja prijavljenog korisnika (i u načinu „prikaži kao“); null dok ga nije birao */
	lang?: string | null;
}

/** Prava koja vrijede samo s opsegom cijeli klaster (dodjela na servis ili oznaku ih ne daje). */
const CLUSTER_ONLY = /^(node|cluster|users|audit)\./;

/** Pravo s opsegom cijeli klaster. Bez `me` (još nije učitan) nema prava. */
export function canCluster(me: Me | null | undefined, perm: string): boolean {
	return !!me && me.cluster.includes(perm);
}

/**
 * Pravo na servisu `svc`; bez servisa pravo na cijelom klasteru. Prava `node.*`, `cluster.*`, `users.*` i
 * `audit.*` gledaju se samo na klasteru, i kad ih dodjela na servis navodi.
 */
export function can(me: Me | null | undefined, perm: string, svc?: string | null): boolean {
	if (!me) return false;
	if (canCluster(me, perm)) return true;
	if (CLUSTER_ONLY.test(perm) || !svc) return false;
	return me.services[svc]?.includes(perm) ?? false;
}

/** Pravo na barem jednom servisu ili opsegu (npr. „Novi servis“ uz `svc.create` na oznaci tima). */
export function canAnyService(me: Me | null | undefined, perm: string): boolean {
	if (!me) return false;
	if (CLUSTER_ONLY.test(perm)) return canCluster(me, perm);
	return canCluster(me, perm) || me.anyService.includes(perm);
}

/** „Prikaži kao“: sve izmjene su onemogućene (poslužitelj ih odbija s 403 VIEW_AS_READ_ONLY). */
export function viewingAs(me: Me | null | undefined): boolean {
	return !!me?.viewAs;
}

/** Smije li korisnik prihvatiti ili pregaziti drift: servis traži `svc.deploy` na njemu, Caddy i node `cluster.settings`. */
export function canResolveDrift(me: Me | null | undefined, d: Pick<Drift, 'kind' | 'subject'>): boolean {
	return d.kind === 'service' ? can(me, 'svc.deploy', d.subject) : canCluster(me, 'cluster.settings');
}

/** Ima li korisnik ijedno pravo koje daje kartice Postavki (mockup `SETT`). */
export function canSettings(me: Me | null | undefined): boolean {
	return ['cluster.settings', 'users.manage', 'audit.view'].some((p) => canCluster(me, p));
}

/** Kartica Postavki i pravo na klasteru koje traži (mockup `SETT`). */
export interface SettingsTab {
	href: string;
	/** ključ prijevoda */
	label: string;
	perm: string;
}

export const SETTINGS_TABS: SettingsTab[] = [
	{ href: '/settings/cluster', label: 'postavke.karticaKlaster', perm: 'cluster.settings' },
	{ href: '/settings/backup', label: 'postavke.karticaBackup', perm: 'cluster.settings' },
	{ href: '/settings/profiles', label: 'postavke.karticaProfili', perm: 'cluster.settings' },
	{ href: '/settings/keys', label: 'postavke.karticaKljucevi', perm: 'cluster.settings' },
	{ href: '/settings/catalog', label: 'postavke.karticaKatalog', perm: 'cluster.settings' },
	{ href: '/settings/git', label: 'postavke.karticaGit', perm: 'cluster.settings' },
	{ href: '/settings/caddy', label: 'postavke.karticaCaddy', perm: 'cluster.settings' },
	{ href: '/settings/monitoring', label: 'postavke.karticaNadzor', perm: 'cluster.settings' },
	{ href: '/settings/registries', label: 'postavke.karticaRegistryji', perm: 'cluster.settings' },
	{ href: '/settings/secrets', label: 'postavke.karticaTajne', perm: 'cluster.settings' },
	{ href: '/settings/users', label: 'postavke.karticaKorisnici', perm: 'users.manage' },
	{ href: '/settings/roles', label: 'postavke.karticaUloge', perm: 'users.manage' },
	{ href: '/settings/ldap', label: 'postavke.karticaLdap', perm: 'users.manage' },
	{ href: '/settings/audit', label: 'postavke.karticaAudit', perm: 'audit.view' }
];

/** Kartice Postavki koje korisnik vidi, redom. */
export function settingsTabs(me: Me | null | undefined): SettingsTab[] {
	return SETTINGS_TABS.filter((x) => canCluster(me, x.perm));
}

/** Opseg dodjele čitljivo: `cluster` „cijeli klaster“, `service:x` „servis x“, `label:tim=y` „oznaka tim=y“. */
export function scopeText(scope: string): string {
	if (scope === 'cluster') return t('opseg.klaster');
	if (scope.startsWith('service:')) return t('opseg.servis', { ime: scope.slice('service:'.length) });
	if (scope.startsWith('label:')) return t('opseg.oznaka', { oznaka: scope.slice('label:'.length) });
	return scope;
}

/**
 * Dodjele korisnika kao tekst („Vlasnik servisa na servis nextcloud, …“); `roleNames` daje ime uloge po id-u.
 * `form` `na` za banner, `zarez` za izbornik (mockup `hdr` i `toggleMenu`).
 */
export function grantsText(grants: UserGrant[], roleNames: Record<string, string>, form: 'na' | 'zarez'): string {
	const key = form === 'na' ? 'prikaziKao.ulogaNa' : 'prikaziKao.ulogaOpseg';
	return grants
		.map((g) => t(key, { uloga: roleNames[g.role] ?? g.role, opseg: scopeText(g.scope) }))
		.join(form === 'na' ? ', ' : '; ');
}

/** Breakglass (u bilo kojem obliku slova) se ne gleda kroz „prikaži kao“; kontroler ga odbija s 422. */
export function isBreakglass(username: string): boolean {
	return username.toLowerCase() === 'breakglass';
}
