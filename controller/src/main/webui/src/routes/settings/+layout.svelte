<script lang="ts">
	import { page } from '$app/state';
	import { SETTINGS_TABS, settingsTabs, viewingAs } from '#lib/access.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Deny from '#lib/ui/Deny.svelte';
	import LinkTabs from '#lib/ui/LinkTabs.svelte';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	/** kartice po pravima (mockup `SETT`); kontroler i dalje provjerava svaki poziv */
	const tabs = $derived(settingsTabs(session.me).map((x) => ({ href: x.href, label: t(x.label), perm: x.perm })));
	const current = $derived(SETTINGS_TABS.find((x) => page.url.pathname.startsWith(x.href)) ?? null);
	const allowed = $derived(current === null || tabs.some((x) => x.href === current.href));
	const active = $derived(current?.href ?? tabs[0]?.href ?? '');
	/**
	 * „Prikaži kao“ je samo za čitanje: sve kontrole kartice su onemogućene (kontroler ionako odbija izmjene s 403).
	 * Audit log ima samo filtere (čitanje), pa ostaje upotrebljiv.
	 */
	const readOnly = $derived(viewingAs(session.me) && current?.href !== '/settings/audit');
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('postavke.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('postavke.naslov')}</h1>
	</div>
</div>

{#if tabs.length === 0}
	<Deny perm="postavke" />
{:else}
	<LinkTabs {tabs} {active}>
		{#if allowed && readOnly}
			<div class="note info ro" role="note">{t('postavke.samoCitanjePrikaziKao')}</div>
			<fieldset class="bare" disabled data-testid="settings-readonly">
				{@render children()}
			</fieldset>
		{:else if allowed}
			{@render children()}
		{:else if current}
			<Deny perm={current.perm} />
		{/if}
	</LinkTabs>
{/if}

<style>
	fieldset.bare {
		border: 0;
		margin: 0;
		padding: 0;
		min-width: 0;
	}

	.ro {
		margin-bottom: 14px;
	}
</style>
