<script lang="ts">
	import { goto } from '$app/navigation';
	import { canCluster } from '#lib/access.ts';
	import { api, describe } from '#lib/api.ts';
	import LineChart from '#lib/charts/LineChart.svelte';
	import Sparkline from '#lib/charts/Sparkline.svelte';
	import { t, tn } from '#lib/i18n/t.ts';
	import { poll } from '#lib/live.svelte.ts';
	import RangePicker from '#lib/charts/RangePicker.svelte';
	import {
		baseCert,
		emptyPoints,
		fmtMs,
		fmtPct,
		fmtRate,
		sortedRoutes,
		type Range,
		type TrafficView
	} from '#lib/metrics.ts';
	import { session } from '#lib/session.svelte.ts';
	import Deny from '#lib/ui/Deny.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/** Promet kroz Caddy na edgeu (mockup `vTraffic`); osvježava se svakih 15 s dok je kartica vidljiva. */
	const RANGES: Range[] = ['1h', '24h', '7d', '30d', '90d'];

	const me = $derived(session.me);
	const allowed = $derived(canCluster(me, 'node.view'));

	let range = $state<Range>('24h');
	let view = $state<TrafficView | null>(null);
	let error = $state<string | null>(null);

	$effect(() => {
		if (!allowed) return;
		const r = range;
		return poll(async () => {
			try {
				const v = await api.metricsTraffic(r);
				if (r === range) view = v;
				error = null;
			} catch (e) {
				error = describe(e);
			}
		}, 15_000);
	});

	const routes = $derived(sortedRoutes(view?.routes ?? []));
	const realRoutes = $derived(routes.filter((r) => r.kind !== 'other'));
	const totalRps = $derived(
		routes.reduce((a, r) => (r.rps == null ? a : (a ?? 0) + r.rps), null as number | null)
	);
	const cert = $derived(view ? baseCert(view.certDays, session.status?.baseDomain ?? null) : null);

	function open(service: string | null) {
		if (service) goto(`/services/${encodeURIComponent(service)}`);
	}
</script>

{#if me && !allowed}
	<Deny perm="node.view" />
{:else if me}
	<div class="ph">
		<div>
			<div class="crumb">{t('promet.mrvice', { edge: view?.edge ?? '–' })}</div>
			<h1>{t('promet.naslov')}</h1>
		</div>
		{#if view}
			<div class="meta">
				<b>{fmtRate(totalRps)}</b>
				{t('promet.reqs')},
				<b>{realRoutes.length}</b>
				{tn('promet.ruta', realRoutes.length)}{#if cert},
					{t('promet.certifikat')} <b>{cert.domain}</b>
					<span class:warn={cert.days < 14} class:expired={cert.days < 0} data-testid="cert-days"
						>{cert.days < 0
							? tn('promet.istekao', -cert.days, { n: -cert.days })
							: tn('promet.josDana', cert.days, { n: cert.days })}</span
					>{/if}
			</div>
		{/if}
		<span class="sp"></span>
		<RangePicker bind:value={range} options={RANGES} />
	</div>

	{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}

	<div class="g2 mb">
		<div>
			<h3 class="s">{t('promet.zahtjevaS')}</h3>
			<LineChart points={view?.totals.rps ?? emptyPoints()} unit="" {range} label={t('promet.zahtjevaS')} />
		</div>
		<div>
			<h3 class="s">{t('promet.pet')}</h3>
			<LineChart
				points={view?.totals.e5pct ?? emptyPoints()}
				unit="%"
				{range}
				tone="err"
				label={t('promet.petOpis')}
			/>
		</div>
	</div>

	<Panel legend={t('promet.rute')}>
		{#if view && routes.length === 0}
			<p class="empty">{t('promet.prazno')}</p>
		{:else if view}
			<table class="tight">
				<thead>
					<tr>
						<th>{t('promet.domena')}</th>
						<th>{t('promet.servis')}</th>
						<th>{t('promet.upstream')}</th>
						<th>{t('promet.reqs')}</th>
						<th>{t('promet.p95')}</th>
						<th>{t('promet.pet')}</th>
						<th class="w-spark">{t('promet.min60')}</th>
					</tr>
				</thead>
				<tbody>
					{#each routes as r (r.kind + ':' + r.domain)}
						{@const bad = r.e5pct != null && r.e5pct > 1}
						<tr
							class:click={!!r.service}
							data-testid="route-row"
							onclick={() => open(r.service)}
							onkeydown={(e) => e.key === 'Enter' && open(r.service)}
							tabindex={r.service ? 0 : undefined}
						>
							<td class="u">{r.kind === 'other' ? t('promet.ostalo') : r.domain}</td>
							<td>
								{#if r.service}{r.service}{#if r.container}<span class="mu"> / {r.container}</span>{/if}
								{:else}<span class="mu">{t(`promet.vrsta.${r.kind}`)}</span>{/if}
							</td>
							<td class="mu">
								{#if r.upstreamHealthy != null}
									<Led
										state={r.upstreamHealthy ? 'ok' : 'err'}
										title={r.upstreamHealthy ? t('promet.upZdrav') : t('promet.upNezdrav')}
									/>
								{/if}
								{r.upstream ?? ''}
							</td>
							<td>{fmtRate(r.rps)}</td>
							<td>{fmtMs(r.p95Ms)}</td>
							<td class:bad data-testid="e5">{fmtPct(r.e5pct)}</td>
							<td><Sparkline values={r.spark ?? []} width={160} height={20} tone={bad ? 'err' : 'ink'} /></td>
						</tr>
					{/each}
				</tbody>
			</table>
		{:else if !error}
			<p class="empty">{t('promet.ucitavam')}</p>
		{/if}
	</Panel>
{/if}

<style>
	.mb {
		margin-bottom: 30px;
	}

	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
	}

	.msg {
		margin-bottom: 20px;
	}

	.warn {
		color: var(--or2);
		font-weight: 700;
	}

	.expired {
		color: var(--err);
	}

	td.bad {
		color: var(--err);
		font-weight: 700;
	}

	.w-spark {
		width: 160px;
	}
</style>
