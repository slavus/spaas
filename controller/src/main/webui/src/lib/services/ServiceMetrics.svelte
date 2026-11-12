<script lang="ts">
	import { api, describe } from '../api';
	import LineChart from '../charts/LineChart.svelte';
	import RangePicker from '../charts/RangePicker.svelte';
	import { t } from '../i18n/t';
	import { poll } from '../live.svelte';
	import {
		emptyPoints,
		fmtBytes,
		fmtMs,
		fmtPct,
		fmtRate,
		lastValue,
		scaled,
		type Range,
		type ServiceMetricsView
	} from '../metrics';
	import { serviceLimits } from './metrics';

	/**
	 * Grafovi kartice Pregled servisa (mockup `svcOverview`): CPU (% zbroja limita, bez limita % jedne jezgre), RAM
	 * (linija praga na 90 % limita) i zahtjevi (req/s, p95 u zaglavlju); neizloženi servis umjesto zahtjeva ima
	 * „nije izložen“. Osvježava se svakih 15 s; `view` je dostupan stranici (kontejneri, disk).
	 */
	interface Props {
		service: string;
		view?: ServiceMetricsView | null;
	}

	let { service, view = $bindable(null) }: Props = $props();

	const RANGES: Range[] = ['1h', '24h', '7d'];
	let range = $state<Range>('24h');
	let error = $state<string | null>(null);

	$effect(() => {
		const s = service;
		const r = range;
		return poll(async () => {
			try {
				const v = await api.metricsService(s, r);
				if (s === service && r === range) view = v;
				error = null;
			} catch (e) {
				error = describe(e);
			}
		}, 15_000);
	});

	const limits = $derived(serviceLimits(view));
	const cpuSeries = $derived(view?.series?.cpu ?? emptyPoints());
	const cpuPoints = $derived(limits.cpu ? scaled(cpuSeries, 1 / limits.cpu) : cpuSeries);
	const cpuNow = $derived(lastValue(view?.series?.cpu));
	const memNow = $derived(lastValue(view?.series?.mem));
	const exposed = $derived(!!view?.domain);
	const cores = new Intl.NumberFormat('hr-HR', { maximumFractionDigits: 2 });
</script>

<div class="head">
	<RangePicker bind:value={range} options={RANGES} />
	{#if error}<span class="bad-t small" role="alert">{error}</span>{/if}
</div>
<div class="g3">
	<div>
		<div class="ch">
			<b>{t('servisMetrike.cpu')}</b>
			<span class="mu">
				{#if limits.cpu}{t('servisMetrike.cpuOd', {
						v: fmtPct(cpuNow == null ? null : cpuNow / limits.cpu),
						limit: cores.format(limits.cpu)
					})}
				{:else}{t('servisMetrike.cpuJezgra', { v: fmtPct(cpuNow) })}{/if}
			</span>
		</div>
		<LineChart
			points={cpuPoints}
			unit="%"
			max={limits.cpu ? 100 : undefined}
			hot={limits.cpu ? 75 : undefined}
			height={130}
			{range}
			label={t('servisMetrike.cpu')}
		/>
	</div>
	<div>
		<div class="ch">
			<b>{t('servisMetrike.ram')}</b>
			<span class="mu">
				{#if limits.mem}{t('servisMetrike.ramOd', { v: fmtBytes(memNow), limit: fmtBytes(limits.mem) })}
				{:else}{fmtBytes(memNow)}{/if}
			</span>
		</div>
		<LineChart
			points={view?.series?.mem ?? emptyPoints()}
			unit=""
			fmt={fmtBytes}
			max={limits.mem ?? undefined}
			hot={limits.mem ? limits.mem * 0.9 : undefined}
			height={130}
			{range}
			label={t('servisMetrike.ram')}
		/>
	</div>
	<div>
		<div class="ch">
			<b>{t('servisMetrike.zahtjevi')}</b>
			<span class="mu">
				{#if exposed}{t('servisMetrike.zahtjeviNow', {
						rps: fmtRate(view?.traffic?.rps),
						p95: fmtMs(view?.traffic?.p95Ms)
					})}{:else}{t('servisMetrike.interni')}{/if}
			</span>
		</div>
		{#if view && !exposed}
			<div class="na">{t('servisMetrike.nijeIzlozen')}</div>
		{:else}
			<LineChart
				points={view?.series?.rps ?? emptyPoints()}
				unit=""
				height={130}
				{range}
				label={t('servisMetrike.zahtjevi')}
			/>
		{/if}
	</div>
</div>

<style>
	.head {
		display: flex;
		gap: 14px;
		align-items: center;
		margin-bottom: 12px;
	}

	.small {
		font-size: 12px;
	}

	.g3 {
		display: grid;
		grid-template-columns: repeat(3, minmax(0, 1fr));
		gap: 30px;
		align-items: start;
		margin-bottom: 26px;
	}

	@media (max-width: 1100px) {
		.g3 {
			grid-template-columns: 1fr;
		}
	}

	.ch {
		display: flex;
		justify-content: space-between;
		gap: 10px;
		margin-bottom: 6px;
		font-size: 13px;
	}

	.na {
		border: 1.5px dashed var(--soft);
		height: 130px;
		display: grid;
		place-items: center;
		color: var(--mu);
		font-size: 13px;
	}
</style>
