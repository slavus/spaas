<script lang="ts">
	import { onMount } from 'svelte';
	import { api, type CommitInfo, type Drift, type NodeSummary, type ServiceSummary } from '#lib/api.ts';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import ServicesTable from '#lib/ServicesTable.svelte';
	import { session } from '#lib/session.svelte.ts';
	import Topology from '#lib/Topology.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let services = $state<ServiceSummary[]>([]);
	let nodes = $state<NodeSummary[]>([]);
	let drifts = $state<Drift[]>([]);
	let history = $state<CommitInfo[]>([]);
	let error = $state<string | null>(null);

	const failed = $derived(services.filter((s) => s.state === 'apply-failed'));
	const containers = $derived(services.reduce((a, s) => a + s.containers.length, 0));

	onMount(async () => {
		try {
			[services, drifts, history, nodes] = await Promise.all([
				api.services(),
				api.drift(),
				api.history(8),
				api.nodes()
			]);
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
		}
	});
</script>

<div class="ph"><h1>{t('pregled.naslov')}</h1></div>

{#if error}
	<div class="note bad" role="alert">{t('greska.opcenito', { poruka: error })}</div>
{/if}

<div class="mb">
	<Panel
		legend={t('pregled.topologija')}
		sub={t('pregled.topologijaBroj', { n: nodes.length, s: services.length, k: containers })}
	>
		<Topology {nodes} {services} baseDomain={session.status?.baseDomain ?? null} />
	</Panel>
</div>

<div class="gm">
	<Panel legend={t('pregled.servisi')} sub={t('pregled.servisiBroj', { n: services.length })}>
		<ServicesTable {services} />
	</Panel>
	<div class="stack">
		<Panel legend={t('pregled.pazi')}>
			{#if drifts.length === 0 && failed.length === 0}
				<p class="mu ok-line">{t('pregled.paziPrazno')}</p>
			{/if}
			{#each drifts as d (d.service)}
				<div class="att">
					<Led state="drift" />
					<span><b>{d.service}</b> <span class="mu">{t('pregled.drift', { node: d.node })}</span></span>
					<a class="u" href="/history?drift={d.service}">{t('pregled.pogledaj')}</a>
				</div>
			{/each}
			{#each failed as s (s.name)}
				<div class="att">
					<Led state="err" />
					<span><b>{s.name}</b> <span class="mu">{t('pregled.neuspjelo')}</span></span>
					<a class="u" href="/services/{s.name}">{t('pregled.pogledaj')}</a>
				</div>
			{/each}
		</Panel>
		<Panel legend={t('pregled.povijest')}>
			{#if history.length === 0}
				<p class="mu">{t('povijest.prazno')}</p>
			{/if}
			{#each history as c, i (c.id)}
				<a class="cmt" class:now={i === 0} href="/history?commit={c.id}">
					<i></i>
					<p>{c.message}</p>
					<small>{c.shortId}, {when(c.time)}, {c.author}</small>
				</a>
			{/each}
			{#snippet foot()}<a class="u" href="/history">{t('pregled.povijestSve')}</a>{/snippet}
		</Panel>
	</div>
</div>

<style>
	.mb {
		margin-bottom: 22px;
	}
	.ok-line {
		padding: 6px 0;
		font-size: 13px;
	}
</style>
