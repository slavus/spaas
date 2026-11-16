<script lang="ts">
	import { onMount } from 'svelte';
	import { canCluster } from '#lib/access.ts';
	import {
		api,
		type BackupSummary,
		type CommitInfo,
		type RunningJob,
		type Drift,
		type NodeSummary,
		type ServiceSummary
	} from '#lib/api.ts';
	import Sparkline from '#lib/charts/Sparkline.svelte';
	import HistoryCompact from '#lib/HistoryCompact.svelte';
	import MyServices from '#lib/home/MyServices.svelte';
	import RecoveryKeyBanner from '#lib/home/RecoveryKeyBanner.svelte';
	import { clusterSummary, fromServer, type HomeAttention } from '#lib/home.ts';
	import { t } from '#lib/i18n/t.ts';
	import { poll } from '#lib/live.svelte.ts';
	import {
		DEFAULT_THRESHOLDS,
		fmtMs,
		fmtPct,
		fmtRate,
		type AttentionItem,
		type OverviewMetrics
	} from '#lib/metrics.ts';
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
	let history = $state<CommitInfo[]>([]);
	let running = $state<RunningJob[]>([]);
	let backups = $state<BackupSummary[]>([]);
	let error = $state<string | null>(null);
	/** pažnja s poslužitelja (filtrirana po pravima) i metrike Pregleda, osvježavaju se svakih 15 s */
	let attention = $state<AttentionItem[]>([]);
	let overview = $state<OverviewMetrics | null>(null);
	/** kad je pažnja zadnji put uspješno osvježena (ms) i sat za „osvježeno prije N s“ */
	let refreshedAt = $state<number | null>(null);
	let now = $state(Date.now());

	/** bez `node.view` na klasteru: „Moji servisi“ umjesto topologije i nodeova (mockup `vHome`) */
	const nodeView = $derived(canCluster(session.me, 'node.view'));

	const items = $derived(fromServer(attention));
	const sum = $derived(clusterSummary(nodes, services, items.length));
	const ago = $derived(refreshedAt == null ? null : Math.max(0, Math.round((now - refreshedAt) / 1000)));

	function led(i: HomeAttention): 'drift' | 'err' | 'warn' | 'ok' {
		if (i.kind === 'drift') return 'drift';
		// nova verzija nije problem: zelena LED kao u mockupu
		if (i.kind === 'upgrade') return 'ok';
		return i.severity === 'error' ? 'err' : 'warn';
	}

	/** servisi, drift, povijest i backupi su filtrirani po pravima; nodeovi samo uz `node.view` */
	async function load() {
		try {
			const [svc, dr, tl, nd, bk] = await Promise.all([
				api.services(),
				api.drift(),
				api.history(8),
				nodeView ? api.nodes() : Promise.resolve([]),
				nodeView ? Promise.resolve([]) : api.backups()
			]);
			services = svc;
			drifts = dr;
			history = tl.commits;
			running = tl.running;
			nodes = nd;
			backups = bk;
		} catch (e) {
			error = e instanceof Error ? e.message : String(e);
		}
	}

	/** pažnja (svi) i metrike (uz `node.view`); greška metrika ne skriva pažnju i obrnuto */
	async function refresh() {
		const withMetrics = nodeView;
		const [att, ov] = await Promise.allSettled([
			api.attentionAll(),
			withMetrics ? api.metricsOverview() : Promise.resolve(null)
		]);
		if (att.status === 'fulfilled') {
			attention = att.value ?? [];
			refreshedAt = Date.now();
		}
		if (ov.status === 'fulfilled') overview = ov.value;
	}

	$effect(() => poll(refresh, 15_000));

	$effect(() => {
		const id = setInterval(() => (now = Date.now()), 1000);
		return () => clearInterval(id);
	});

	onMount(load);
</script>

{#snippet attentionPanel()}
	<Panel legend={t('pregled.pazi')} sub={items.length ? String(items.length) : undefined}>
		{#if items.length === 0}
			<p class="mu ok-line">{t('pregled.paziPrazno')}</p>
		{/if}
		{#each items as i (i.key)}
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
		{#snippet foot()}<span data-testid="osvjezeno"
				>{ago == null ? t('pregled.osvjezenoNikad') : t('pregled.osvjezeno', { n: ago })}</span
			>{/snippet}
	</Panel>
{/snippet}

<RecoveryKeyBanner />

{#if !nodeView}
	<div class="ph">
		<div>
			<div class="crumb">{session.status?.cluster ?? ''}</div>
			<h1>{t('mojiServisi.naslov')}</h1>
		</div>
		<div class="meta"><b>{services.length}</b> {t('mojiServisi.broj')}</div>
	</div>
	{#if error}
		<div class="note bad" role="alert">{t('greska.opcenito', { poruka: error })}</div>
	{/if}
	<div class="gm">
		<Panel legend={t('mojiServisi.servisi')}>
			<MyServices {services} {backups} />
		</Panel>
		<div class="stack">
			{@render attentionPanel()}
			<Panel legend={t('pregled.povijest')}>
				<HistoryCompact commits={history} {drifts} {running} onchanged={load} />
				{#snippet foot()}<span>{t('mojiServisi.povijestOpis')}</span><a class="u" href="/history"
						>{t('pregled.povijestSve')}</a
					>{/snippet}
			</Panel>
		</div>
	</div>
{:else}
	<div class="ph"><h1>{t('pregled.naslov')}</h1></div>

	{#if error}
		<div class="note bad" role="alert">{t('greska.opcenito', { poruka: error })}</div>
	{/if}

	<div class="mb">
		<Panel
			legend={t('pregled.topologija')}
			sub={t('pregled.topologijaBroj', { n: nodes.length, s: services.length, k: sum.containers })}
		>
			<Topology
				{nodes}
				{services}
				baseDomain={session.status?.baseDomain ?? null}
				load={overview?.nodes ?? {}}
				{attention}
				rps={overview?.rps ?? null}
				certDays={overview?.certDays ?? {}}
				thresholds={overview?.thresholds ?? {}}
				mode={session.status?.network ?? null}
				runtime={session.status?.runtime ?? null}
			/>
		</Panel>
	</div>

	<div class="g3 mb">
		<Panel legend={t('pregled.klaster')}>
			<dl class="kl">
				<dt>{t('pregled.klasterNodeoviServisi')}</dt>
				<dd><b>{sum.nodes}</b> / <b>{sum.services}</b></dd>
				<dt>{t('pregled.klasterKontejneri')}</dt>
				<dd><b>{sum.containers}</b></dd>
				<dt>{t('pregled.pazi')}</dt>
				<dd class:bad-t={sum.attention > 0}><b>{sum.attention}</b></dd>
				<dt>{t('pregled.zahtjeva')}</dt>
				<dd data-testid="klaster-rps"><b>{fmtRate(overview?.rps)}</b></dd>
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
		{@render attentionPanel()}
		<Panel legend={t('pregled.najopterecenije')}>
			{#if overview && overview.busiest.length > 0}
				<table class="tight">
					<thead>
						<tr>
							<th>{t('pregled.stupacNode')}</th>
							<th>{t('pregled.stupacCpu')}</th>
							<th>{t('pregled.stupacRam')}</th>
							<th>{t('pregled.stupacDisk')}</th>
						</tr>
					</thead>
					<tbody>
						{#each overview.busiest as n (n.node)}
							{@const th = overview.thresholds?.[n.node] ?? DEFAULT_THRESHOLDS}
							<tr data-testid="busy-row">
								<td><a href="/nodes/{n.node}"><b class="nb">{n.node}</b></a></td>
								{#each [[n.cpu, th.cpu], [n.mem, th.mem], [n.disk, th.disk]] as [v, lim], k (k)}
									<td class="w-m">
										{#if v == null}<span class="mu">–</span>{:else}
											<div class="mrow" class:hot={v > (lim ?? 75)}>
												<Meter value={v} hot={lim ?? 75} title={fmtPct(v)} /><b>{fmtPct(v)}</b>
											</div>
										{/if}
									</td>
								{/each}
							</tr>
						{/each}
					</tbody>
				</table>
			{:else}
				<p class="mu ok-line">{t('pregled.nemaOcitanja')}</p>
			{/if}
			{#snippet foot()}<span
					>{t('pregled.prikazanoNodeova', { k: overview?.busiest.length ?? 0, n: nodes.length })}</span
				><a class="u" href="/nodes">{t('pregled.sviNodeovi')}</a>{/snippet}
		</Panel>
	</div>

	<div class="gm">
		<div class="stack">
			<Panel legend={t('pregled.promet')} sub={t('pregled.prometSub')}>
				{#if overview && overview.top5.length > 0}
					<table class="tight">
						<thead>
							<tr>
								<th>{t('pregled.stupacDomena')}</th>
								<th>{t('pregled.stupacReqs')}</th>
								<th>{t('pregled.stupacP95')}</th>
								<th>{t('pregled.stupac5xx')}</th>
								<th class="w-sp">{t('pregled.stupacPromet')}</th>
							</tr>
						</thead>
						<tbody>
							{#each overview.top5 as r (r.domain)}
								{@const bad = r.e5pct != null && r.e5pct > 1}
								<tr data-testid="top-row">
									<td>
										{#if r.service}<a class="u" href="/services/{r.service}">{r.domain}</a>{:else}{r.domain}{/if}
									</td>
									<td>{fmtRate(r.rps)}</td>
									<td>{fmtMs(r.p95Ms)}</td>
									<td class:bad data-testid="e5">{fmtPct(r.e5pct)}</td>
									<td><Sparkline values={r.spark ?? []} width={200} height={22} tone={bad ? 'err' : 'ink'} /></td>
								</tr>
							{/each}
						</tbody>
					</table>
				{:else}
					<p class="mu ok-line">{t('pregled.prometPrazno')}</p>
				{/if}
				{#snippet foot()}<span>{t('pregled.prometIzvor')}</span><a class="u" href="/traffic"
						>{t('pregled.savPromet')}</a
					>{/snippet}
			</Panel>
			<Panel legend={t('pregled.servisi')} sub={t('pregled.servisiBroj', { n: services.length })}>
				<ServicesTable {services} />
			</Panel>
		</div>
		<Panel legend={t('pregled.povijest')}>
			<HistoryCompact commits={history} {drifts} {running} onchanged={load} />
			{#snippet foot()}<a class="u" href="/history">{t('pregled.povijestSve')}</a>{/snippet}
		</Panel>
	</div>
{/if}

<style>
	.mb {
		margin-bottom: 22px;
	}
	.g3 {
		display: grid;
		grid-template-columns: repeat(3, minmax(0, 1fr));
		gap: 30px;
		align-items: start;
	}
	@media (max-width: 1100px) {
		.g3 {
			grid-template-columns: 1fr;
		}
	}
	.nb {
		font-weight: 500;
	}
	.w-m {
		width: 26%;
	}
	.w-sp {
		width: 200px;
	}
	.mrow {
		display: grid;
		grid-template-columns: 1fr 52px;
		gap: 8px;
		align-items: center;
	}
	.mrow b {
		font-weight: 500;
		text-align: end;
		font-size: 12.5px;
		white-space: nowrap;
	}
	.mrow.hot b {
		color: var(--or2);
	}
	td.bad {
		color: var(--err);
		font-weight: 700;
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
