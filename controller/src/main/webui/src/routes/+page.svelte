<script lang="ts">
	import { onMount } from 'svelte';
	import {
		api,
		type CommitInfo,
		type RunningJob,
		type Drift,
		type Issue,
		type NodeSummary,
		type ServiceSummary
	} from '#lib/api.ts';
	import HistoryCompact from '#lib/HistoryCompact.svelte';
	import { attentionItems, clusterSummary, type AttentionItem } from '#lib/home.ts';
	import { t } from '#lib/i18n/t.ts';
	import { gb } from '#lib/nodes/nodes.ts';
	import ServicesTable from '#lib/ServicesTable.svelte';
	import { session } from '#lib/session.svelte.ts';
	import Topology from '#lib/Topology.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Meter from '#lib/ui/Meter.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let services = $state<ServiceSummary[]>([]);
	let nodes = $state<NodeSummary[]>([]);
	let drifts = $state<Drift[]>([]);
	let nodeIssues = $state<Record<string, Issue[]>>({});
	let history = $state<CommitInfo[]>([]);
	let running = $state<RunningJob[]>([]);
	let error = $state<string | null>(null);

	const items = $derived(attentionItems(drifts, services, nodeIssues));
	const sum = $derived(clusterSummary(nodes, services, items.length));

	function led(i: AttentionItem): 'drift' | 'err' | 'warn' | 'ok' {
		if (i.kind === 'drift') return 'drift';
		// nova verzija nije problem: zelena LED kao u mockupu
		if (i.kind === 'upgrade') return 'ok';
		return i.severity === 'error' ? 'err' : 'warn';
	}

	async function load() {
		try {
			const [svc, dr, tl, nd] = await Promise.all([api.services(), api.drift(), api.history(8), api.nodes()]);
			services = svc;
			drifts = dr;
			history = tl.commits;
			running = tl.running;
			nodes = nd;
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
		}
	}

	onMount(async () => {
		// pažnja nodeova ne smije srušiti Pregled (čita edge iz keša)
		api.attention().then(
			(a) => (nodeIssues = a ?? {}),
			() => (nodeIssues = {})
		);
		await load();
	});
</script>

<div class="ph"><h1>{t('pregled.naslov')}</h1></div>

{#if error}
	<div class="note bad" role="alert">{t('greska.opcenito', { poruka: error })}</div>
{/if}

<div class="mb">
	<Panel
		legend={t('pregled.topologija')}
		sub={t('pregled.topologijaBroj', { n: nodes.length, s: services.length, k: sum.containers })}
	>
		<Topology {nodes} {services} baseDomain={session.status?.baseDomain ?? null} />
	</Panel>
</div>

<div class="gm">
	<Panel legend={t('pregled.servisi')} sub={t('pregled.servisiBroj', { n: services.length })}>
		<ServicesTable {services} />
	</Panel>
	<div class="stack">
		<Panel legend={t('pregled.klaster')}>
			<dl class="kl">
				<dt>{t('pregled.klasterNodeoviServisi')}</dt>
				<dd><b>{sum.nodes}</b> / <b>{sum.services}</b></dd>
				<dt>{t('pregled.klasterKontejneri')}</dt>
				<dd><b>{sum.containers}</b></dd>
				<dt>{t('pregled.pazi')}</dt>
				<dd class:bad-t={sum.attention > 0}><b>{sum.attention}</b></dd>
				<dt>{t('pregled.klasterRam')}</dt>
				<dd data-testid="klaster-ram">
					{#if sum.ramNodes > 0}
						<Meter value={sum.ramUsedMb} max={sum.ramTotalMb} />
						<small>{t('pregled.klasterRamVrijednost', { used: gb(sum.ramUsedMb, 0), total: gb(sum.ramTotalMb, 0) })}</small>
						{#if sum.ramNodes < sum.nodes}
							<small class="mu">{t('pregled.klasterRamDio', { k: sum.ramNodes, n: sum.nodes })}</small>
						{/if}
					{:else}
						<span class="mu">?</span>
					{/if}
				</dd>
			</dl>
		</Panel>
		<Panel legend={t('pregled.pazi')} sub={items.length ? String(items.length) : undefined}>
			{#if items.length === 0}
				<p class="mu ok-line">{t('pregled.paziPrazno')}</p>
			{/if}
			{#each items as i, k (k)}
				<div class="att">
					<Led state={led(i)} />
					<span>
						{#if i.subject}<b>{i.subject}</b>{/if}
						<span class="mu">
							{#if i.kind === 'drift' && i.driftKind === 'caddy'}{t('pregled.driftCaddy')}
							{:else if i.kind === 'drift' && i.driftKind === 'node'}{t('pregled.driftNode')}
							{:else if i.kind === 'drift'}{t('pregled.drift', { node: i.node ?? '' })}
							{:else if i.kind === 'failed'}{t('pregled.neuspjelo')}
							{:else}{i.text}{/if}
						</span>
					</span>
					<a class="u" href={i.href}>{t('pregled.pogledaj')}</a>
				</div>
			{/each}
		</Panel>
		<Panel legend={t('pregled.povijest')}>
			<HistoryCompact commits={history} {drifts} {running} onchanged={load} />
			{#snippet foot()}<a class="u" href="/history">{t('pregled.povijestSve')}</a>{/snippet}
		</Panel>
	</div>
</div>

<style>
	.mb {
		margin-bottom: 22px;
	}
	.kl {
		display: grid;
		grid-template-columns: auto 1fr;
		gap: 8px 16px;
		align-items: center;
		font-size: 13px;
	}
	.kl dt {
		color: var(--mu);
	}
	.kl dd {
		display: grid;
		gap: 3px;
		justify-items: start;
	}
	.kl dd small {
		font-size: 11px;
	}
	.kl dd :global(.meter) {
		width: 100%;
	}
	.ok-line {
		padding: 6px 0;
		font-size: 13px;
	}
</style>
