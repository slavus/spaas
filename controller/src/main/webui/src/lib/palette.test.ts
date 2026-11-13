import { afterEach, describe, expect, it, vi } from 'vitest';
import { tick } from 'svelte';
import { fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import type { Me } from '#lib/access.ts';
import type { ServiceSummary, Status } from '#lib/api.ts';
import { t } from '#lib/i18n/t.ts';
import { buildItems, filterItems, shortcutKeys, type PaletteItem } from '#lib/palette.ts';
import { session } from '#lib/session.svelte.ts';

const goto = vi.fn();
vi.mock('$app/navigation', () => ({ goto: (...a: unknown[]) => goto(...a) }));

const { default: CommandPalette } = await import('#lib/ui/CommandPalette.svelte');

function me(over: Partial<Me> = {}): Me {
	return {
		username: 'ana',
		displayName: null,
		source: 'local',
		mfa: true,
		viewAs: null,
		cluster: [],
		services: {},
		anyService: [],
		rbacInvalid: null,
		...over
	};
}

const ADMIN = [
	'node.view',
	'node.manage',
	'cluster.settings',
	'users.manage',
	'audit.view',
	'svc.view',
	'svc.create',
	'svc.logs'
];

const status = (over: Partial<Status> = {}): Status => ({
	head: 'abc1234',
	repoError: null,
	driftError: null,
	cluster: 'prod',
	baseDomain: 'example.com',
	nodes: ['fsn01', 'hel01'],
	edgeNode: 'fsn01',
	...over
});

const svc = (name: string, node: string, extra: Partial<ServiceSummary> = {}): ServiceSummary => ({
	name,
	node,
	domain: null,
	state: 'ok',
	containers: [],
	...extra
});

const hrefs = (items: PaletteItem[]) => items.map((i) => i.href);

afterEach(() => {
	vi.unstubAllGlobals();
	goto.mockReset();
	session.me = null;
	session.status = null;
});

describe('stavke palete', () => {
	it('itemsFilteredByPerms', () => {
		const services = [svc('nextcloud', 'hel01'), svc('gitea', 'hel01')];
		// samo pregled servisa nextcloud (bez logova): stranice servisa, bez nodeova, postavki i novog servisa
		const viewer = me({ services: { nextcloud: ['svc.view'] }, anyService: ['svc.view'] });
		const v = buildItems(viewer, status({ nodes: [] }), services, []);
		expect(hrefs(v)).toEqual([
			'/',
			'/services',
			'/backups',
			'/history',
			'/services/nextcloud',
			'/services/nextcloud?tab=backup'
		]);
		expect(v.find((i) => i.href === '/services/nextcloud')).toMatchObject({ label: 'nextcloud', kind: 'servis' });

		// sve: nodeovi, promet, rute, kartice postavki, novi servis, logovi i nodeovi
		const admin = me({ cluster: ADMIN, anyService: ['svc.view', 'svc.create', 'svc.logs'] });
		const a = hrefs(buildItems(admin, status(), services, ['fsn01', 'hel01']));
		for (const h of [
			'/nodes',
			'/traffic',
			'/routes',
			'/settings/cluster',
			'/settings/users',
			'/settings/audit',
			'/new',
			'/services/gitea?tab=logovi',
			'/nodes/fsn01',
			'/nodes/hel01'
		]) {
			expect(a).toContain(h);
		}

		// „prikaži kao“ je samo za čitanje: bez „Novi servis“
		const viewing = buildItems({ ...admin, viewAs: 'ivo' }, status(), services, ['fsn01']);
		expect(hrefs(viewing)).not.toContain('/new');
		expect(hrefs(viewing)).toContain('/services/gitea');

		// preuzet servis koji nije usklađen nema karticu backupa
		const adopted = buildItems(admin, status(), [svc('stari', 'hel01', { adoption: 'unmanaged' })], []);
		expect(hrefs(adopted)).toContain('/services/stari');
		expect(hrefs(adopted)).not.toContain('/services/stari?tab=backup');
	});

	it('diacriticsInsensitive', () => {
		const items: PaletteItem[] = [
			{ label: 'Ključevi', href: '/settings/keys', kind: 'postavke' },
			{ label: 'Đurđevac', href: '/nodes/d', kind: 'node' },
			{ label: 'Povijest', href: '/history', kind: 'stranica' }
		];
		expect(hrefs(filterItems(items, 'KLJUC'))).toEqual(['/settings/keys']);
		expect(hrefs(filterItems(items, 'durd'))).toEqual(['/nodes/d']);
		expect(hrefs(filterItems(items, 'ključ'))).toEqual(['/settings/keys']);
		expect(filterItems(items, '')).toHaveLength(3);
	});

	it('prefixRankedFirst', () => {
		const items: PaletteItem[] = [
			{ label: 'Katalog', href: '/settings/catalog', kind: 'postavke' },
			{ label: 'backup logovi', href: '/b', kind: 'akcija' },
			{ label: 'logovi nextcloud', href: '/l', kind: 'akcija' }
		];
		// početak natpisa, zatim početak riječi, zatim sadržaj
		expect(hrefs(filterItems(items, 'log'))).toEqual(['/l', '/b', '/settings/catalog']);
		const many = Array.from({ length: 30 }, (_, i): PaletteItem => ({ label: `svc${i}`, href: `/s/${i}`, kind: 'servis' }));
		expect(filterItems(many, 'svc')).toHaveLength(12);
	});
});

describe('paleta naredbi', () => {
	function setup() {
		session.me = me({ cluster: ['node.view'], services: { nextcloud: ['svc.view'] }, anyService: ['svc.view'] });
		session.status = status();
		vi.stubGlobal(
			'fetch',
			vi.fn(async () => new Response(JSON.stringify([svc('nextcloud', 'hel01')]), { status: 200 }))
		);
		render(CommandPalette);
	}

	it('ctrlKOpensAndEscCloses', async () => {
		setup();
		expect(screen.queryByRole('dialog')).toBeNull();
		await fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
		const dialog = await screen.findByRole('dialog', { name: t('paleta.naslov') });
		const input = screen.getByRole('combobox');
		await waitFor(() => expect(input).toHaveFocus());
		expect(dialog).toContainElement(input);
		await fireEvent.keyDown(input, { key: 'Escape' });
		expect(screen.queryByRole('dialog')).toBeNull();

		// Cmd+K (macOS) također otvara
		await fireEvent.keyDown(window, { key: 'K', metaKey: true });
		expect(await screen.findByRole('dialog')).toBeInTheDocument();
	});

	it('ctrlKIgnoredOverModalAndInCodeEditor', async () => {
		setup();
		// otvoren drugi modalni dijalog (Confirm, lozinka): paleta ne otvara drugu zamku fokusa
		const modal = document.createElement('div');
		modal.setAttribute('role', 'dialog');
		modal.setAttribute('aria-modal', 'true');
		document.body.append(modal);
		try {
			await fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
			expect(screen.queryByRole('dialog', { name: t('paleta.naslov') })).toBeNull();
		} finally {
			modal.remove();
		}

		// uređivač koda (compose, .env, profil): prečac ostaje uređivaču
		const ed = document.createElement('textarea');
		ed.className = 'ed';
		document.body.append(ed);
		try {
			const ev = new KeyboardEvent('keydown', { key: 'k', ctrlKey: true, bubbles: true, cancelable: true });
			ed.dispatchEvent(ev);
			await tick();
			expect(ev.defaultPrevented).toBe(false);
			expect(screen.queryByRole('dialog', { name: t('paleta.naslov') })).toBeNull();
		} finally {
			ed.remove();
		}

		// obično polje: prečac radi
		await fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
		expect(await screen.findByRole('dialog', { name: t('paleta.naslov') })).toBeInTheDocument();
	});

	it('shortcutLabelPerPlatform: ⌘K na macOS-u, inače Ctrl+K', () => {
		expect(shortcutKeys({ platform: 'MacIntel' })).toEqual({ label: 'paleta.precacMac', hint: 'paleta.otvoriOpisMac' });
		expect(shortcutKeys({ platform: 'iPad' })).toEqual({ label: 'paleta.precacMac', hint: 'paleta.otvoriOpisMac' });
		expect(shortcutKeys({ platform: 'Linux x86_64' })).toEqual({ label: 'paleta.precac', hint: 'paleta.otvoriOpis' });
		expect(shortcutKeys(undefined)).toEqual({ label: 'paleta.precac', hint: 'paleta.otvoriOpis' });
		expect(t('paleta.precacMac')).toContain('⌘');
		expect(t('paleta.otvoriOpisMac')).toContain('⌘');
	});

	it('arrowsAndEnterNavigate', async () => {
		setup();
		await fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
		const input = await screen.findByRole('combobox');
		await fireEvent.input(input, { target: { value: 'next' } });
		// servis se učitava nakon otvaranja
		await waitFor(() => expect(screen.getAllByRole('option').map((o) => o.textContent)).toContain('nextcloud' + t('paleta.vrsta.servis') + ', hel01'));
		const options = () => screen.getAllByRole('option');
		expect(options()[0]).toHaveAttribute('aria-selected', 'true');
		await fireEvent.keyDown(input, { key: 'ArrowDown' });
		await tick();
		expect(options()[1]).toHaveAttribute('aria-selected', 'true');
		expect(input).toHaveAttribute('aria-activedescendant', options()[1].id);
		await fireEvent.keyDown(input, { key: 'ArrowUp' });
		await fireEvent.keyDown(input, { key: 'ArrowUp' });
		expect(options()[0]).toHaveAttribute('aria-selected', 'true');
		await fireEvent.keyDown(input, { key: 'ArrowDown' });
		const target = options()[1];
		const href = target.dataset.href;
		await fireEvent.keyDown(input, { key: 'Enter' });
		expect(goto).toHaveBeenCalledWith(href);
		expect(screen.queryByRole('dialog')).toBeNull();
	});
});
