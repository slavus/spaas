<script lang="ts">
	import LineChart from '../charts/LineChart.svelte';
	import { t } from '../i18n/t';
	import { emptyPoints, hot, lastValue, type NodeMetricsView } from '../metrics';

	/** Grafovi noda za zadnja 24 h (mockup `nodeOverview`): CPU i RAM u % s linijom praga 75 %. */
	interface Props {
		view: NodeMetricsView | null;
	}

	let { view }: Props = $props();

	const cpu = $derived(view?.series?.cpu ?? emptyPoints());
	const mem = $derived(view?.series?.mem ?? emptyPoints());
</script>

<div class="g2 mb">
	<div>
		<h3 class="s">{t('node.cpuGraf')}</h3>
		<LineChart
			points={cpu}
			unit="%"
			max={100}
			hot={75}
			range="24h"
			tone={hot(lastValue(cpu)) ? 'err' : 'ink'}
			label={t('node.cpuGraf')}
		/>
	</div>
	<div>
		<h3 class="s">{t('node.ramGraf')}</h3>
		<LineChart points={mem} unit="%" max={100} hot={75} range="24h" label={t('node.ramGraf')} />
	</div>
</div>

<style>
	.mb {
		margin-bottom: 22px;
	}

	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
	}
</style>
