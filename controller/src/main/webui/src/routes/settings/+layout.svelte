<script lang="ts">
	import { page } from '$app/state';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import LinkTabs from '#lib/ui/LinkTabs.svelte';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	const tabs = [
		{ href: '/settings/backup', label: t('postavke.karticaBackup') },
		{ href: '/settings/profiles', label: t('postavke.karticaProfili') },
		{ href: '/settings/keys', label: t('postavke.karticaKljucevi') },
		{ href: '/settings/catalog', label: t('postavke.karticaKatalog') },
		{ href: '/settings/git', label: t('postavke.karticaGit') },
		{ href: '/settings/caddy', label: t('postavke.karticaCaddy') },
		{ href: '/settings/registries', label: t('postavke.karticaRegistryji') }
	];
	const active = $derived(tabs.find((x) => page.url.pathname.startsWith(x.href))?.href ?? tabs[0].href);
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('postavke.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('postavke.naslov')}</h1>
	</div>
</div>

<LinkTabs {tabs} {active}>
	{@render children()}
</LinkTabs>
