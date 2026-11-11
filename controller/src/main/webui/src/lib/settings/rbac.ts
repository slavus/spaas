import { api, type RoleView, type ServiceSpec, type UserView } from '../api';
import { scopeText } from '../access';
import { t } from '../i18n/t';

export { scopeText };

/** Porijeklo izravne dodjele u `rbac.yml` (`Rbac.ORIGIN_DIRECT`). */
export const ORIGIN_DIRECT = 'izravno';

/** Oznaka tima na servisu (`labels.tim`) i u opsegu `label:tim=<v>`. */
export const TEAM_LABEL = 'tim';

/** Ugrađene uloge koje se dodjeljuju samo na cijelom klasteru (kontroler drugačije odbija s 422). */
export const CLUSTER_ONLY_ROLES = ['admin', 'operator'];

/** Promjena jedne uloge u matrici: dodana i oduzeta prava; `created`/`deleted` za novu i obrisanu ulogu. */
export interface RoleDiff {
	role: string;
	added: string[];
	removed: string[];
	created?: boolean;
	deleted?: boolean;
}

/**
 * Razlika matrice prava prije i poslije (sažetak prije spremanja uloga): redom uloga iz `after`, zatim obrisane.
 * Uloge bez promjene se izostavljaju.
 */
export function matrixDiff(before: RoleView[], after: RoleView[]): RoleDiff[] {
	const old = new Map(before.map((r) => [r.id, r]));
	const out: RoleDiff[] = [];
	for (const r of after) {
		const prev = old.get(r.id);
		if (!prev) {
			out.push({ role: r.id, added: [...r.perms], removed: [], created: true });
			continue;
		}
		const added = r.perms.filter((p) => !prev.perms.includes(p));
		const removed = prev.perms.filter((p) => !r.perms.includes(p));
		if (added.length || removed.length || prev.name !== r.name) out.push({ role: r.id, added, removed });
	}
	const now = new Set(after.map((r) => r.id));
	for (const r of before) {
		if (!now.has(r.id)) out.push({ role: r.id, added: [], removed: [...r.perms], deleted: true });
	}
	return out;
}

/** Izravne dodjele korisnika (iz `rbac.yml`), bez dodjela iz LDAP grupa, `app.yml` i ugrađenih. */
export function directGrants(u: Pick<UserView, 'grants'>): { role: string; scope: string }[] {
	return u.grants.filter((g) => g.origin === ORIGIN_DIRECT).map((g) => ({ role: g.role, scope: g.scope }));
}

/** Porijeklo dodjele za prikaz u zagradi: prazno za izravnu, DN grupe za LDAP, inače kakvo jest. */
export function originText(origin: string): string {
	if (origin === ORIGIN_DIRECT) return '';
	if (origin.startsWith('LDAP ')) return origin.slice('LDAP '.length);
	return origin;
}

/** Postojeće vrijednosti oznake `tim`: sa servisa i iz opsega postojećih dodjela i mapiranja, abecedno. */
export function teamsFrom(specs: { labels?: Record<string, string> | null }[], scopes: string[]): string[] {
	const out = new Set<string>();
	for (const s of specs) {
		const v = s.labels?.[TEAM_LABEL];
		if (v) out.add(v);
	}
	const prefix = `label:${TEAM_LABEL}=`;
	for (const sc of scopes) {
		if (sc.startsWith(prefix) && sc.length > prefix.length) out.add(sc.slice(prefix.length));
	}
	return [...out].sort((a, b) => a.localeCompare(b));
}

/** Izbor opsega dodjele: cijeli klaster, servis i oznaka `tim=` (tekst kao u `rbac.yml`). */
export function scopeOptions(services: string[], teams: string[]): { value: string; label: string }[] {
	return [
		'cluster',
		...services.map((s) => `service:${s}`),
		...teams.map((v) => `label:${TEAM_LABEL}=${v}`)
	].map((value) => ({ value, label: scopeText(value) }));
}

/** Ime uloge po id-u (nepoznata uloga ostaje id). */
export function roleName(roles: RoleView[], id: string): string {
	return roles.find((r) => r.id === id)?.name ?? id;
}

/** Dodjela čitljivo: „Čitač na oznaka tim=web“. */
export function grantText(roles: RoleView[], g: { role: string; scope: string }): string {
	return t('korisnici.ulogaNa', { uloga: roleName(roles, g.role), opseg: scopeText(g.scope) });
}

/**
 * Id nove uloge iz imena (`[a-z][a-z0-9-]{1,31}` kao u `rbac.yml`): mala slova bez dijakritika, ostalo crtica;
 * zauzet id dobiva broj.
 */
export function roleIdFor(name: string, taken: string[]): string {
	let base = name
		.toLowerCase()
		.replace(/đ/g, 'd')
		.normalize('NFD')
		.replace(/[̀-ͯ]/g, '')
		.replace(/[^a-z0-9]+/g, '-')
		.replace(/^-+|-+$/g, '');
	if (!/^[a-z]/.test(base)) base = `uloga-${base}`.replace(/-+$/, '');
	base = base.slice(0, 28).replace(/-+$/, '');
	if (base.length < 2) base = 'uloga';
	let id = base;
	for (let i = 2; taken.includes(id); i++) id = `${base}-${i}`;
	return id;
}

/** Servisi klastera za izbor opsega i LDAP servisa: imena i `spec` svakog (oznaka tima, `internal`, `expose`). */
export interface ServiceFacts {
	names: string[];
	specs: ServiceSpec[];
}

/**
 * Imena servisa i dio `spec`a iz popisa servisa (oznake i `internal`), jednim zahtjevom. `withExpose`: interni
 * servisi dobivaju i `expose` (port nije u popisu) iz detalja, samo oni (izbor LDAP servisa); interni servis čiji se
 * detalj ne može pročitati ostaje bez `expose`.
 */
export async function loadServiceFacts(withExpose = false): Promise<ServiceFacts> {
	const list = (await api.services()).slice().sort((a, b) => a.name.localeCompare(b.name));
	const specs: ServiceSpec[] = list.map((s) => ({
		name: s.name,
		node: s.node,
		labels: s.labels ?? null,
		internal: s.internal ?? false
	}));
	if (withExpose) {
		await Promise.all(
			specs
				.filter((s) => s.internal)
				.map((s) =>
					api.service(s.name).then(
						(d) => (s.expose = d.spec.expose ?? null),
						() => undefined
					)
				)
		);
	}
	return { names: list.map((s) => s.name), specs };
}
