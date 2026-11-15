import { can, canAnyService, canCluster, settingsTabs, viewingAs, type Me } from './access';
import type { ServiceSummary, Status } from './api';
import { t } from './i18n/t';

/** Stavka palete naredbi (Ctrl+K): natpis, odredište, vrsta i dodatak (npr. node servisa). */
export type PaletteItem = {
	label: string;
	href: string;
	kind: 'stranica' | 'postavke' | 'akcija' | 'servis' | 'node';
	hint?: string;
};

/** Najviše stavki na popisu (mockup `palDraw`). */
export const MAX_ITEMS = 12;

/**
 * Ključevi kataloga za prečac palete: na macOS-u (i iPadu) ⌘K, inače Ctrl+K. Prima `navigator` (ili ništa, npr.
 * na poslužitelju).
 */
export function shortcutKeys(nav: { platform?: string } | undefined): { label: string; hint: string } {
	return /mac|iphone|ipad/i.test(nav?.platform ?? '')
		? { label: 'paleta.precacMac', hint: 'paleta.otvoriOpisMac' }
		: { label: 'paleta.precac', hint: 'paleta.otvoriOpis' };
}

/**
 * Prečac palete se ne preuzima kad je otvoren drugi modalni dijalog (dvije zamke fokusa) ni u uređivaču koda
 * (`textarea.ed`: compose, .env, profil, Caddyfile), gdje pripada uređivaču.
 */
export function paletteShortcutBlocked(target: EventTarget | null, doc: Document): boolean {
	if (doc.querySelector('[aria-modal="true"]')) return true;
	return target instanceof Element && !!target.closest('textarea.ed');
}

/**
 * Stavke palete (mockup `openPalette`), samo ono što korisnik smije otvoriti: stranice prema navigaciji, kartice
 * Postavki prema pravima, „Novi servis“ uz `svc.create` (ne u načinu „prikaži kao“, koji je samo za čitanje), po
 * vidljivom servisu servis, backup (upravljani servis) i logovi (`svc.logs`), te nodeovi uz `node.view`. Kontroler
 * svaku stranicu ionako provjerava sam.
 */
export function buildItems(me: Me | null, status: Status | null, services: ServiceSummary[], nodes: string[]): PaletteItem[] {
	const svcView = canAnyService(me, 'svc.view');
	const nodeView = canCluster(me, 'node.view');
	const page = (label: string, href: string, show: boolean): PaletteItem[] =>
		show ? [{ label: t(label), href, kind: 'stranica' }] : [];
	const items: PaletteItem[] = [
		...page('nav.pregled', '/', true),
		...page('nav.servisi', '/services', svcView),
		...page('nav.nodeovi', '/nodes', nodeView),
		...page('nav.promet', '/traffic', nodeView),
		...page('nav.backupi', '/backups', svcView),
		...page('nav.rute', '/routes', nodeView),
		...page('nav.povijest', '/history', true),
		...settingsTabs(me).map((s): PaletteItem => ({ label: t(s.label), href: s.href, kind: 'postavke' }))
	];
	if (canAnyService(me, 'svc.create') && !viewingAs(me)) {
		items.push({ label: t('nav.noviServis'), href: '/new', kind: 'akcija' });
	}
	for (const s of services) {
		if (!can(me, 'svc.view', s.name)) continue;
		const href = `/services/${encodeURIComponent(s.name)}`;
		items.push({ label: s.name, href, kind: 'servis', hint: s.node });
		// preuzet servis koji još nije usklađen nema karticu backupa
		if (!s.adoption || s.adoption === 'managed') {
			items.push({ label: t('paleta.backup', { ime: s.name }), href: `${href}?tab=backup`, kind: 'akcija' });
		}
		if (can(me, 'svc.logs', s.name)) {
			items.push({ label: t('paleta.logovi', { ime: s.name }), href: `${href}?tab=logovi`, kind: 'akcija' });
		}
	}
	if (nodeView) {
		for (const n of nodes) {
			items.push({
				label: n,
				href: `/nodes/${encodeURIComponent(n)}`,
				kind: 'node',
				...(status?.edgeNode === n ? { hint: 'gateway' } : {})
			});
		}
	}
	return items;
}

/** Mala slova bez dijakritika (`č` → `c`, `đ` → `d`), za traženje neovisno o načinu upisa. */
export function fold(text: string): string {
	return text
		.toLowerCase()
		.normalize('NFD')
		.replace(/\p{M}/gu, '')
		.replace(/đ/g, 'd');
}

/** Rang pogotka: 0 početak natpisa, 1 početak riječi (natpis ili dodatak), 2 bilo gdje; -1 bez pogotka. */
function rank(item: PaletteItem, q: string): number {
	const label = fold(item.label);
	const hay = `${label} ${fold(t(`paleta.vrsta.${item.kind}`))} ${fold(item.hint ?? '')}`;
	if (label.startsWith(q)) return 0;
	const at = (from: number): number => hay.indexOf(q, from);
	for (let i = at(0); i >= 0; i = at(i + 1)) {
		if (i === 0 || !/[\p{L}\p{N}]/u.test(hay[i - 1])) return 1;
	}
	return hay.includes(q) ? 2 : -1;
}

/**
 * Stavke koje odgovaraju upitu, bez obzira na velika i mala slova i dijakritike: prvo one kojima natpis ili riječ
 * počinje upitom, zatim ostale; unutar ranga redoslijed ostaje. Najviše {@link MAX_ITEMS}.
 */
export function filterItems(items: PaletteItem[], q: string): PaletteItem[] {
	const query = fold(q.trim());
	if (!query) return items.slice(0, MAX_ITEMS);
	return items
		.map((item, i) => ({ item, i, r: rank(item, query) }))
		.filter((x) => x.r >= 0)
		.sort((a, b) => a.r - b.r || a.i - b.i)
		.slice(0, MAX_ITEMS)
		.map((x) => x.item);
}
