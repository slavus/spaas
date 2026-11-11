import type { AccessRow } from '../api';

/** Kartica Pristup: što redak dopušta i kako se prikazuje porijeklo dodjele (mockup `svcAccess`). */
export type AccessKind = 'direct' | 'directOther' | 'ldap' | 'appYml' | 'builtin';

/**
 * `direct`: izravna dodjela s opsegom ovog servisa (jedina koja se ovdje uklanja); `directOther`: izravna dodjela na
 * klaster ili oznaku (uređuje se u Postavkama → Korisnici); `ldap`: iz LDAP grupe; `appYml`: `admins` u app.yml; `builtin`: ugrađena uloga računa breakglass.
 */
export function accessKind(r: AccessRow, service: string): AccessKind {
	if (r.origin === 'izravno') return r.scope === `service:${service}` ? 'direct' : 'directOther';
	if (r.origin.startsWith('LDAP ')) return 'ldap';
	if (r.origin === 'app.yml') return 'appYml';
	return 'builtin';
}

/** Redovi po korisniku, pa po ulozi (kontroler ih već šalje tako; ovdje za stabilan prikaz nakon izmjene). */
export function sortedRows(rows: AccessRow[]): AccessRow[] {
	return [...rows].sort((a, b) => a.user.localeCompare(b.user) || a.role.localeCompare(b.role));
}
