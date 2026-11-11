import type { AccessRow } from '../api';

/** Kartica Pristup: što redak dopušta i kako se prikazuje porijeklo dodjele (mockup `svcAccess`). */
export type AccessKind = 'direct' | 'directOther' | 'ldap' | 'appYml';

/**
 * `direct`: izravna dodjela s opsegom ovog servisa (jedina koja se ovdje uklanja); `directOther`: izravna dodjela na
 * klaster ili oznaku (uređuje se u Postavkama → Korisnici); `ldap`: iz LDAP grupe; `appYml`: `admins` u app.yml.
 */
export function accessKind(r: AccessRow, service: string): AccessKind {
	if (r.origin === 'izravno') return r.scope === `service:${service}` ? 'direct' : 'directOther';
	if (r.origin.startsWith('LDAP ')) return 'ldap';
	return 'appYml';
}

/** Redovi po korisniku, pa po ulozi (kontroler ih već šalje tako; ovdje za stabilan prikaz nakon izmjene). */
export function sortedRows(rows: AccessRow[]): AccessRow[] {
	return [...rows].sort((a, b) => a.user.localeCompare(b.user) || a.role.localeCompare(b.role));
}
