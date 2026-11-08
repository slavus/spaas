<script lang="ts">
	import { onMount } from 'svelte';
	import { api, type ServiceSummary } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import ServicesTable from '#lib/ServicesTable.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let services = $state<ServiceSummary[]>([]);
	let error = $state<string | null>(null);

	onMount(async () => {
		try {
			services = await api.services();
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
		}
	});
</script>

<div class="ph"><h1>{t('servisi.naslov')}</h1></div>

{#if error}
	<div class="note bad" role="alert">{t('greska.opcenito', { poruka: error })}</div>
{/if}

<Panel legend={t('pregled.servisi')} sub={t('pregled.servisiBroj', { n: services.length })}>
	<ServicesTable {services} />
</Panel>
