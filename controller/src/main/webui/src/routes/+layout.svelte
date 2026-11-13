<script lang="ts">
	import '#lib/styles/tokens.css';
	import favicon from '#lib/assets/favicon.svg';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import {
		canAnyService,
		canCluster,
		grantsText,
		isBreakglass,
		settingsTabs,
		viewingAs
	} from '#lib/access.ts';
	import { api, describe, UnauthorizedError, type UserView } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { language, LANGUAGES, TRANSLATIONS_GUIDE, type Lang } from '#lib/i18n/languages.ts';
	import { initLang, locale, setLang } from '#lib/i18n/locale.svelte.ts';
	import '#lib/styles/fonts.css';
	import { refreshStatus, refreshSync, session, SYNC_REFRESH_MS } from '#lib/session.svelte.ts';
	import { shortcutKeys } from '#lib/palette.ts';
	import SshKeyDialog from '#lib/settings/SshKeyDialog.svelte';
	import PasswordDialog from '#lib/PasswordDialog.svelte';
	import { ago } from '#lib/format.ts';
	import { clearToasts, toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import CommandPalette from '#lib/ui/CommandPalette.svelte';
	import Toasts from '#lib/ui/Toasts.svelte';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	// prijava i čarobnjak postavljanja: bez zaglavlja aplikacije i bez učitavanja sesije
	const bare = $derived(page.url.pathname.startsWith('/login') || page.url.pathname.startsWith('/setup'));

	const me = $derived(session.me);
	const viewing = $derived(viewingAs(me));
	const settingsHref = $derived(settingsTabs(me)[0]?.href ?? null);

	// paleta naredbi (Ctrl+K i gumb u zaglavlju)
	let paletteOpen = $state(false);

	/** „sync prije …“: vrijeme sinkronizacije vidi tko vidi nodeove ili ijedan servis (kao `/api/status`) */
	const seesSync = $derived(canCluster(me, 'node.view') || canAnyService(me, 'svc.view'));
	/** trenutak za relativno vrijeme sinkronizacije; osvježava se svakih 5 s */
	let now = $state(Date.now());
	$effect(() => {
		if (!me) return;
		now = Date.now();
		const timer = setInterval(() => (now = Date.now()), 5000);
		return () => clearInterval(timer);
	});
	/** stanje sinkronizacije se osvježava samo (bez `head`, koji obrasci drže kao `expectedHead`) */
	$effect(() => {
		if (!me || !seesSync) return;
		// skrivena kartica ne pita poslužitelj; prvi otkucaj nakon povratka na karticu ga osvježi
		const timer = setInterval(() => {
			if (!document.hidden) void refreshSync();
		}, SYNC_REFRESH_MS);
		return () => clearInterval(timer);
	});
	/** prečac palete prema platformi (⌘K na macOS-u) */
	const paletteKeys = shortcutKeys(typeof navigator === 'undefined' ? undefined : navigator);

	/** Navigacija prema pravima (mockup `hdr`); skrivanje je samo za udobnost, kontroler provjerava svaki poziv. */
	const nav = $derived(
		[
			{ href: '/', label: 'nav.pregled', match: (p: string) => p === '/', show: true },
			{
				href: '/services',
				label: 'nav.servisi',
				match: (p: string) => p.startsWith('/services'),
				show: canAnyService(me, 'svc.view')
			},
			{
				href: '/nodes',
				label: 'nav.nodeovi',
				match: (p: string) => p.startsWith('/nodes'),
				show: canCluster(me, 'node.view')
			},
			{
				href: '/traffic',
				label: 'nav.promet',
				match: (p: string) => p.startsWith('/traffic'),
				show: canCluster(me, 'node.view')
			},
			{
				href: '/backups',
				label: 'nav.backupi',
				match: (p: string) => p.startsWith('/backups'),
				show: canAnyService(me, 'svc.view')
			},
			{
				href: '/routes',
				label: 'nav.rute',
				match: (p: string) => p.startsWith('/routes'),
				show: canCluster(me, 'node.view')
			},
			{ href: '/history', label: 'nav.povijest', match: (p: string) => p.startsWith('/history'), show: true },
			{
				href: settingsHref ?? '/settings',
				label: 'nav.postavke',
				match: (p: string) => p.startsWith('/settings'),
				show: settingsHref !== null
			}
		].filter((n) => n.show)
	);

	/** Greška pri učitavanju sesije ili stanja; 401 nije greška nego preusmjerenje na prijavu (api.ts). */
	let bootError = $state<string | null>(null);

	$effect(() => {
		if (bare || session.me) return;
		boot();
	});

	const VIEW_AS_KEY = 'spaas-view-as';

	async function boot() {
		bootError = null;
		try {
			const m = await api.me();
			// jezik se bira usporedno s učitavanjem stanja; greška pri tome ne smeta sučelju (ostaje dosadašnji)
			void initLang(m.lang, async () => (await api.publicInfo()).defaultLanguage).catch(() => {});
			session.me = m;
			session.viewAsLabel = m.viewAs ? (session.viewAsLabel ?? storedLabel(m.viewAs)) : null;
			await refreshStatus();
		} catch (e) {
			if (!(e instanceof UnauthorizedError)) {
				bootError = describe(e);
			}
		}
	}

	/** opis gledanog korisnika iz ove kartice preglednika (preživi osvježavanje stranice) */
	function storedLabel(user: string): string | null {
		try {
			const v = JSON.parse(sessionStorage.getItem(VIEW_AS_KEY) ?? 'null') as { user: string; label: string } | null;
			return v?.user === user ? v.label : null;
		} catch {
			return null;
		}
	}

	function storeLabel(v: { user: string; label: string } | null) {
		try {
			if (v) sessionStorage.setItem(VIEW_AS_KEY, JSON.stringify(v));
			else sessionStorage.removeItem(VIEW_AS_KEY);
		} catch {
			// bez spremišta banner nakon osvježavanja navodi samo ime
		}
	}

	async function logout() {
		menuOpen = false;
		try {
			await api.logout();
		} finally {
			session.me = null;
			session.status = null;
			session.viewAsLabel = null;
			storeLabel(null);
			clearToasts();
			await goto('/login');
		}
	}

	// izbornik korisnika: „prikaži kao“ (samo uz users.manage, izvan tog načina) i odjava
	let menuOpen = $state(false);
	let users = $state<UserView[] | null>(null);
	let roleNames = $state<Record<string, string>>({});
	let menuError = $state<string | null>(null);
	const canViewAs = $derived(canCluster(me, 'users.manage') && !viewing);
	const viewable = $derived(
		(users ?? []).filter((u) => !u.disabled && !isBreakglass(u.username) && u.username !== me?.username)
	);

	let menuEl = $state<HTMLElement | null>(null);
	let avatarEl = $state<HTMLElement | null>(null);
	let userEl = $state<HTMLElement | null>(null);

	const menuItems = (): HTMLElement[] =>
		menuEl
			? [...menuEl.querySelectorAll<HTMLElement>('[role="menuitem"]:not([disabled]), [role="menuitemradio"]')]
			: [];

	/**
	 * Jezik sučelja prijavljenog korisnika: odmah u ovom pregledniku, zatim na poslužitelju (i u načinu „prikaži
	 * kao“, jer je to jezik prijavljenog, ne gledanog korisnika).
	 */
	async function chooseLang(lang: Lang) {
		menuError = null;
		await setLang(lang);
		try {
			await api.setLang(lang);
			closeMenu(true);
			toast(t('toast.jezik', { jezik: language(lang).name }));
		} catch (e) {
			menuError = describe(e);
		}
	}

	/** Otvoren izbornik: fokus na prvu stavku (i kad se popis „prikaži kao“ učita kasnije, ako fokus još nije u izborniku). */
	function focusFirst() {
		if (!menuEl || menuEl.contains(document.activeElement)) return;
		menuItems()[0]?.focus();
	}

	$effect(() => {
		if (!menuOpen || !menuEl) return;
		void users;
		queueMicrotask(focusFirst);
	});

	function closeMenu(refocus: boolean) {
		menuOpen = false;
		if (refocus) avatarEl?.focus();
	}

	/** Strelice gore/dolje, Home i End kruže stavkama izbornika (WAI-ARIA menu). */
	function onMenuKey(e: KeyboardEvent) {
		const items = menuItems();
		if (!items.length) return;
		const i = items.indexOf(document.activeElement as HTMLElement);
		let next = -1;
		if (e.key === 'ArrowDown') next = (i + 1) % items.length;
		else if (e.key === 'ArrowUp') next = (i - 1 + items.length) % items.length;
		else if (e.key === 'Home') next = 0;
		else if (e.key === 'End') next = items.length - 1;
		else if (e.key === 'Tab') {
			closeMenu(false);
			return;
		}
		if (next >= 0) {
			e.preventDefault();
			items[next].focus();
		}
	}

	/** Klik izvan izbornika ga zatvara. */
	function onPointerDown(e: PointerEvent) {
		if (menuOpen && userEl && !userEl.contains(e.target as Node)) closeMenu(false);
	}

	async function toggleMenu() {
		menuOpen = !menuOpen;
		if (!menuOpen || !canViewAs) return;
		menuError = null;
		try {
			const [list, rbac] = await Promise.all([api.users(), api.roles().catch(() => null)]);
			users = list;
			roleNames = Object.fromEntries((rbac?.roles ?? []).map((r) => [r.id, r.name]));
		} catch (e) {
			menuError = describe(e);
		}
	}

	/** Uključuje „prikaži kao“; sesija dobiva prava gledanog korisnika, pa se zaglavlje i stranice učitavaju ponovno. */
	async function viewAs(u: UserView) {
		menuError = null;
		try {
			await api.viewAs(u.username);
		} catch (e) {
			menuError = describe(e);
			return;
		}
		const label = t('prikaziKao.opis', {
			izvor: t(`izbornik.izvor.${u.source}`),
			uloge: grantsText(u.grants, roleNames, 'na') || t('prikaziKao.bezUloga')
		});
		menuOpen = false;
		storeLabel({ user: u.username, label });
		toast(t('prikaziKao.gledasKao', { ime: u.username }), t('prikaziKao.samoCitanje'));
		reloadSession(label);
		await goto('/');
	}

	// moj SSH ključ za nodeove (u načinu „prikaži kao“ samo pregled: izmjene odbija poslužitelj)
	let sshKeyOpen = $state(false);

	function openSshKey() {
		menuOpen = false;
		sshKeyOpen = true;
	}

	// promjena vlastite lozinke: samo lokalni računi (i breakglass); LDAP lozinka mijenja se u LDAP-u
	let passwordOpen = $state(false);

	function openPassword() {
		menuOpen = false;
		passwordOpen = true;
	}

	async function endViewAs() {
		try {
			await api.endViewAs();
		} catch (e) {
			bootError = describe(e);
			return;
		}
		storeLabel(null);
		if (me) toast(t('toast.prikaziKaoKraj', { ime: me.username }));
		reloadSession(null);
	}

	/** novi `/me` i stanje; dok se ne učitaju, stranice se ne prikazuju (pa se pri povratku učitavaju ponovno) */
	function reloadSession(label: string | null) {
		session.viewAsLabel = label;
		session.status = null;
		session.me = null;
	}

	$effect(() => {
		void page.url.pathname;
		menuOpen = false;
	});

	function onkeydown(e: KeyboardEvent) {
		if (menuOpen && e.key === 'Escape') closeMenu(true);
	}

	const BREAKGLASS_REVIEW = ['breakglass-used', 'breakglass-attacked'];
	let reviewError = $state<string | null>(null);

	async function breakglassReviewed() {
		reviewError = null;
		try {
			await api.breakglassReviewed();
			await refreshStatus();
		} catch (e) {
			reviewError = describe(e);
		}
	}
</script>

<svelte:head>
	<link rel="icon" href={favicon} />
</svelte:head>

<svelte:window {onkeydown} onpointerdown={onPointerDown} />

{#if bare}
	{@render children()}
{:else if bootError && !session.me}
	<div class="wrap">
		<div class="note bad" role="alert">{bootError}</div>
		<div class="btns retry"><Btn onclick={boot}>{t('greska.ponovi')}</Btn></div>
	</div>
{:else if me}
	<div class="wrap">
		<header class="hdr">
			<a class="logo" href="/">spaas<i>/</i>{session.status?.cluster ?? ''}</a>
			<nav>
				{#each nav as n (n.label)}
					<a href={n.href} class:on={n.match(page.url.pathname)}>{t(n.label)}</a>
				{/each}
			</nav>
			<span class="sp"></span>
			<button
				type="button"
				class="kbd"
				aria-label={t(paletteKeys.hint)}
				aria-haspopup="dialog"
				onclick={() => (paletteOpen = true)}
			>
				<span>{t('paleta.otvori')}</span><b>{t(paletteKeys.label)}</b>
			</button>
			<div class="gitst" class:bad={!!session.status?.repoError} data-testid="gitst">
				{#if session.status?.head}
					<b>{t('git.stanje', { grana: 'main', commit: session.status.head.slice(0, 7) })}</b>
				{:else}
					<span>{t('git.nepoznato')}</span>
				{/if}
				{#if session.status && seesSync}
					<br /><span
						>{session.status.syncedAt
							? t('zaglavlje.sync', { kada: ago(session.status.syncedAt, now) })
							: t('zaglavlje.syncNikad')}</span
					>
				{/if}
			</div>
			{#if canAnyService(me, 'svc.create')}
				<Btn variant="primary" href="/new" disabled={viewing}>{t('nav.noviServis')}</Btn>
			{/if}
			<div class="user" bind:this={userEl}>
				<button
					bind:this={avatarEl}
					type="button"
					class="avatar"
					aria-label={t('izbornik.otvori')}
					aria-haspopup="menu"
					aria-expanded={menuOpen}
					onclick={toggleMenu}
				>
					<b>{(me.displayName ?? me.username).slice(0, 2).toUpperCase()}</b>
					<span class="mu">{me.username}</span>
				</button>
				{#if menuOpen}
					<div class="menu sh" role="menu" tabindex="-1" bind:this={menuEl} onkeydown={onMenuKey}>
						{#if canViewAs}
							<h4>{t('prikaziKao.naslov')}</h4>
							{#if menuError}
								<p class="note bad small" role="alert">{menuError}</p>
							{:else if users === null}
								<p class="mu small">{t('prikaziKao.ucitavam')}</p>
							{:else if viewable.length === 0}
								<p class="mu small">{t('prikaziKao.prazno')}</p>
							{/if}
							{#each viewable as u (u.username)}
								<button type="button" class="it" role="menuitem" onclick={() => viewAs(u)}>
									<span>{u.username} <small class="mu">{t(`izbornik.izvor.${u.source}`)}</small></span>
									<small>{grantsText(u.grants, roleNames, 'zarez') || t('prikaziKao.bezUloga')}</small>
								</button>
							{/each}
						{/if}
						<h4 id="menu-lang">{t('izbornik.jezik')}</h4>
						<div class="langs" role="group" aria-labelledby="menu-lang">
							{#each LANGUAGES as l (l.code)}
								<button
									type="button"
									class="it"
									class:on={l.code === locale.lang}
									role="menuitemradio"
									aria-checked={l.code === locale.lang}
									onclick={() => chooseLang(l.code)}
									><span lang={l.code} dir={l.dir}>{l.name}</span><small
										>{l.code}{#if l.beta}<span class="beta" title={t('jezik.betaOpis')}><Chip variant="ghost">{t('jezik.beta')}</Chip></span>{/if}</small
									></button
								>
							{/each}
						</div>
						{#if language(locale.lang).beta}
							<a class="it" role="menuitem" href={TRANSLATIONS_GUIDE} target="_blank" rel="noopener noreferrer"
								><small class="mu">{t('jezik.strojni')}</small></a
							>
						{/if}
						{#if menuError && !canViewAs}
							<p class="note bad small" role="alert">{menuError}</p>
						{/if}
						{#if !isBreakglass(me.username)}
							<button type="button" class="it" role="menuitem" onclick={openSshKey}
								><span>{t('sshKljuc.moj')}</span>{#if viewing}<small class="mu">{t('sshKljuc.mojUPrikaziKao', { ime: me.username })}</small>{/if}</button
							>
						{/if}
						{#if me.source === 'local'}
							<button type="button" class="it" role="menuitem" disabled={viewing} onclick={openPassword}
								><span>{t('lozinka.izbornik')}</span></button
							>
						{/if}
						<button type="button" class="it" role="menuitem" onclick={logout}><span>{t('nav.odjava')}</span></button>
					</div>
				{/if}
			</div>
		</header>
		{#if viewing}
			<div class="note banner va" role="status" aria-label={t('prikaziKao.banner')}>
				<span>
					<b>{t('prikaziKao.gledasKao', { ime: me.viewAs ?? '' })}</b>
					{#if session.viewAsLabel}{session.viewAsLabel}{/if}
					<span class="mu">· {t('prikaziKao.samoCitanje')}</span>
				</span>
				<button type="button" class="link" onclick={endViewAs}>{t('prikaziKao.natrag', { ime: me.username })}</button>
			</div>
		{/if}
		{#if me.rbacInvalid}
			<div class="note bad banner" role="alert">{t('rbac.neispravan')}{me.rbacInvalid}</div>
		{/if}
		{#each session.status?.clusterAttention ?? [] as a (a.kind)}
			<div class="note banner att" class:bad={a.severity === 'error'}>
				<span>{a.message}</span>
				{#if BREAKGLASS_REVIEW.includes(a.kind) && !isBreakglass(me.username) && !viewing}
					<Btn onclick={breakglassReviewed}>{t('breakglass.pregledano')}</Btn>
				{/if}
			</div>
		{/each}
		{#if reviewError}
			<div class="note bad banner" role="alert">{reviewError}</div>
		{/if}
		{#if bootError}
			<div class="note bad banner" role="alert">{bootError}</div>
		{/if}
		{#if session.status?.repoError}
			<div class="note bad banner"><b>{t('git.greskaRepoa')}</b>{session.status.repoError}</div>
		{/if}
		{#if session.status?.driftError}
			<div class="note banner"><b>{t('git.greskaDrifta')}</b>{session.status.driftError}</div>
		{/if}
		<main>{@render children()}</main>
	</div>
	{#if passwordOpen}
		<PasswordDialog onclose={() => (passwordOpen = false)} />
	{/if}
	{#if sshKeyOpen}
		<SshKeyDialog
			title={t('sshKljuc.moj')}
			load={api.mySshKey}
			save={api.setMySshKey}
			remove={api.deleteMySshKey}
			readonly={viewing}
			self={me.username}
			onclose={() => (sshKeyOpen = false)}
		/>
	{/if}
	<CommandPalette bind:open={paletteOpen} />
	<Toasts />
{/if}

<style>
	.wrap {
		max-width: 1340px;
		margin: 0 auto;
		padding: 22px 32px 70px;
	}

	.hdr {
		display: flex;
		align-items: center;
		gap: 20px;
		padding-bottom: 14px;
		border-bottom: 2px solid var(--ink);
		margin-bottom: 26px;
		flex-wrap: wrap;
	}

	.logo {
		font: 700 28px var(--cond);
		white-space: nowrap;
	}

	.logo i {
		color: var(--or);
		font-style: normal;
	}

	nav {
		display: flex;
		gap: 18px;
	}

	nav a {
		color: var(--mu);
		padding-bottom: 3px;
	}

	nav a:hover {
		color: var(--ink);
	}

	nav a.on {
		color: var(--ink);
		box-shadow: 0 2px 0 var(--or);
	}

	.sp {
		flex: 1;
	}

	.gitst {
		white-space: nowrap;
		font-size: 12px;
		color: var(--mu);
		text-align: end;
		line-height: 1.35;
	}

	.gitst b {
		color: var(--ink);
		font-weight: 500;
	}

	.gitst.bad,
	.gitst.bad b {
		color: var(--err);
	}

	/* gumb palete naredbi (mockup `.kbd`) */
	.kbd {
		display: inline-flex;
		align-items: center;
		gap: 10px;
		border: 2px solid var(--ink);
		background: var(--white);
		color: var(--mu);
		font: inherit;
		font-size: 12px;
		padding: 4px 6px;
		padding-inline-start: 10px;
		cursor: pointer;
		white-space: nowrap;
	}

	.kbd b {
		border: 1px solid var(--soft);
		color: var(--ink);
		font-weight: 500;
		padding: 1px 6px;
	}

	.kbd:hover,
	.kbd:focus-visible {
		color: var(--ink);
	}

	.user {
		position: relative;
	}

	.avatar {
		display: flex;
		align-items: center;
		gap: 8px;
		background: none;
		border: 0;
		cursor: pointer;
		font: inherit;
		font-size: 12px;
		color: var(--ink);
	}

	.avatar b {
		display: inline-grid;
		place-items: center;
		width: 30px;
		height: 30px;
		border: 2px solid var(--ink);
		background: var(--white);
		font-weight: 700;
	}

	.menu {
		position: absolute;
		inset-inline-end: 0;
		top: calc(100% + 8px);
		z-index: 20;
		width: 320px;
		background: var(--white);
		border: 2px solid var(--ink);
		padding: 8px 0;
		display: grid;
	}

	.menu h4 {
		font-size: 11px;
		text-transform: uppercase;
		letter-spacing: 0.04em;
		color: var(--mu);
		padding: 6px 14px 4px;
	}

	.menu p {
		padding: 4px 14px;
	}

	.it {
		display: grid;
		gap: 2px;
		text-align: start;
		background: none;
		border: 0;
		padding: 6px 14px;
		cursor: pointer;
		font: inherit;
		font-size: 13px;
		color: var(--ink);
	}

	.it:hover {
		background: var(--bg, #eef1f4);
	}

	.it small {
		font-size: 11px;
		color: var(--mu);
	}

	.langs {
		display: grid;
		grid-template-columns: 1fr 1fr;
	}

	.it.on {
		font-weight: 700;
	}

	.it .beta {
		margin-inline-start: 6px;
		font-size: 10px;
	}

	a.it {
		text-decoration: none;
	}

	a.it small {
		text-decoration: underline;
	}

	.small {
		font-size: 12px;
	}

	.link {
		background: none;
		border: 0;
		color: var(--ink);
		cursor: pointer;
		text-decoration: underline dotted;
		text-underline-offset: 3px;
		font: inherit;
	}

	.link:hover {
		color: var(--or2);
	}

	.banner {
		margin: -10px 0 22px;
	}

	.va,
	.att {
		display: flex;
		justify-content: space-between;
		align-items: center;
		gap: 14px;
		flex-wrap: wrap;
	}

	.retry {
		margin-top: 16px;
	}
</style>
