<script lang="ts">
	import { page } from '$app/state';
	import { SETTINGS_TABS, settingsTabs } from '#lib/access.ts';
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
		{#if allowed}
			{@render children()}
		{:else if current}
			<Deny perm={current.perm} />
		{/if}
	</LinkTabs>
{/if}
