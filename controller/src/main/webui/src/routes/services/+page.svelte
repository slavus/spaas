<script lang="ts">
	import { onMount } from 'svelte';
	import { canAnyService, viewingAs } from '#lib/access.ts';
	import { api, type ServiceSummary } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import ServicesTable from '#lib/ServicesTable.svelte';
	import {
		emptyFilter,
		filterServices,
		isFiltered,
		nodesOf,
		STATE_FILTERS as STATES,
		teamsOf,
		stateFilterFrom
	} from '#lib/services/list.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let services = $state<ServiceSummary[]>([]);
	let error = $state<string | null>(null);
	// ?filter=upgrade (npr. s Pregleda: „N servisa ima noviju verziju“)
	let filter = $state({ ...emptyFilter(), state: stateFilterFrom(new URL(location.href).searchParams.get('filter')) });

	const shown = $derived(filterServices(services, filter));
	const nodes = $derived(nodesOf(services));
	const teams = $derived(teamsOf(services));
	const containers = $derived(services.reduce((n, s) => n + s.containers.length, 0));

	onMount(async () => {
		try {
			services = await api.services();
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
		}
	});
</script>

<div class="ph">
	<h1>{t('servisi.naslov')}</h1>
	<div class="meta">{t('servisi.meta', { s: services.length, k: containers })}</div>
	<span class="sp"></span>
	{#if canAnyService(session.me, 'svc.create')}
		<Btn variant="primary" href="/new" disabled={viewingAs(session.me)}>{t('nav.noviServis')}</Btn>
	{/if}
</div>

{#if error}
	<div class="note bad" role="alert">{t('greska.opcenito', { poruka: error })}</div>
{/if}

<Panel legend={t('servisi.svi')} sub={t('servisi.prikazano', { n: shown.length, ukupno: services.length })}>
	<div class="fbar">
		<select aria-label={t('servisi.filterNode')} bind:value={filter.node}>
			<option value="">{t('servisi.sviNodeovi')}</option>
			{#each nodes as n (n)}<option value={n}>{n}</option>{/each}
		</select>
		{#if teams.length}
			<select aria-label={t('servisi.filterTim')} bind:value={filter.team}>
				<option value="">{t('servisi.sviTimovi')}</option>
				{#each teams as tm (tm)}<option value={tm}>{tm}</option>{/each}
			</select>
		{/if}
		<select aria-label={t('servisi.filterStanje')} bind:value={filter.state}>
			<option value="">{t('servisi.svaStanja')}</option>
			{#each STATES as st (st)}<option value={st}>{t(`servisi.filter.${st}`)}</option>{/each}
		</select>
		<input
			type="text"
			spellcheck="false"
			placeholder={t('servisi.trazi')}
			aria-label={t('servisi.trazi')}
			bind:value={filter.q}
		/>
		{#if isFiltered(filter)}
			<button type="button" class="clear" onclick={() => (filter = emptyFilter())}>{t('servisi.ocisti')}</button>
		{/if}
	</div>
	<ServicesTable services={shown} filtered={services.length > 0} />
</Panel>

<style>
	.fbar {
		display: flex;
		gap: 10px;
		margin-bottom: 12px;
		align-items: center;
		flex-wrap: wrap;
	}

	.fbar select,
	.fbar input {
		width: auto;
		padding-block: 4px;
		padding-inline: 9px 28px;
		font-size: 12.5px;
		border-width: 1.5px;
	}

	.fbar input {
		padding-inline-end: 9px;
		min-width: 240px;
		margin-inline-start: auto;
	}

	.clear {
		background: none;
		border: 0;
		padding: 0;
		font: inherit;
		font-size: 12.5px;
		text-decoration: underline;
		cursor: pointer;
		color: inherit;
	}
</style>
