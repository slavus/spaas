<script lang="ts">
	import '#lib/styles/tokens.css';
	import favicon from '#lib/assets/favicon.svg';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { api, describe, UnauthorizedError } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { refreshStatus, session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	const bare = $derived(page.url.pathname.startsWith('/login'));

	const nav = [
		{ href: '/', label: 'nav.pregled', match: (p: string) => p === '/' },
		{ href: '/services', label: 'nav.servisi', match: (p: string) => p.startsWith('/services') },
		{ href: '/nodes', label: 'nav.nodeovi', match: (p: string) => p.startsWith('/nodes') },
		{ href: '/backups', label: 'nav.backupi', match: (p: string) => p.startsWith('/backups') },
		{ href: '/routes', label: 'nav.rute', match: (p: string) => p.startsWith('/routes') },
		{ href: '/history', label: 'nav.povijest', match: (p: string) => p.startsWith('/history') },
		{ href: '/settings/backup', label: 'nav.postavke', match: (p: string) => p.startsWith('/settings') }
	];

	/** Greška pri učitavanju sesije ili stanja; 401 nije greška nego preusmjerenje na prijavu (api.ts). */
	let bootError = $state<string | null>(null);

	$effect(() => {
		if (bare || session.user) return;
		boot();
	});

	async function boot() {
		bootError = null;
		try {
			const me = await api.me();
			session.user = me.username;
			await refreshStatus();
		} catch (e) {
			if (!(e instanceof UnauthorizedError)) {
				bootError = describe(e);
			}
		}
	}

	async function logout() {
		try {
			await api.logout();
		} finally {
			session.user = null;
			session.status = null;
			await goto('/login');
		}
	}
</script>

<svelte:head>
	<link rel="icon" href={favicon} />
</svelte:head>

{#if bare}
	{@render children()}
{:else if bootError && !session.user}
	<div class="wrap">
		<div class="note bad" role="alert">{bootError}</div>
		<div class="btns retry"><Btn onclick={boot}>{t('greska.ponovi')}</Btn></div>
	</div>
{:else if session.user}
	<div class="wrap">
		<header class="hdr">
			<a class="logo" href="/">spaas<i>/</i>{session.status?.cluster ?? ''}</a>
			<nav>
				{#each nav as n (n.href)}
					<a href={n.href} class:on={n.match(page.url.pathname)}>{t(n.label)}</a>
				{/each}
			</nav>
			<span class="sp"></span>
			<div class="gitst">
				{#if session.status?.head}
					<b>{t('git.stanje', { grana: 'main', commit: session.status.head.slice(0, 7) })}</b>
				{:else}
					<span>{t('git.nepoznato')}</span>
				{/if}
				<br /><span>{session.user}</span> ·
				<button class="link" type="button" onclick={logout}>{t('nav.odjava')}</button>
			</div>
			<Btn variant="primary" href="/new">{t('nav.noviServis')}</Btn>
		</header>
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
		text-align: right;
		line-height: 1.35;
	}

	.gitst b {
		color: var(--ink);
		font-weight: 500;
	}

	.link {
		background: none;
		border: 0;
		color: var(--mu);
		cursor: pointer;
		text-decoration: underline dotted;
		text-underline-offset: 3px;
		font-size: 12px;
	}

	.link:hover {
		color: var(--or2);
	}

	.banner {
		margin: -10px 0 22px;
	}

	.retry {
		margin-top: 16px;
	}
</style>
