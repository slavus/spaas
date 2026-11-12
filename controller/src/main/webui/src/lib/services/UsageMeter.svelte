<script lang="ts">
	import { t } from '../i18n/t';
	import { fmtBytes, fmtPct } from '../metrics';
	import Meter from '../ui/Meter.svelte';

	/**
	 * CPU ili RAM kontejnera prema limitu iz composea: mjerač (narančast iznad 75 %) i vrijednost; bez limita samo
	 * vrijednost. CPU je u % jedne jezgre, limit u jezgrama; RAM i limit u bajtovima.
	 */
	interface Props {
		value: number | null;
		limit: number | null;
		kind: 'cpu' | 'mem';
	}

	let { value, limit, kind }: Props = $props();

	const cores = new Intl.NumberFormat('hr-HR', { maximumFractionDigits: 2 });
	const pct = $derived(
		value == null || limit == null || limit <= 0 ? null : kind === 'cpu' ? value / limit : (value / limit) * 100
	);
	const text = $derived(
		value == null
			? '–'
			: kind === 'cpu'
				? limit == null
					? fmtPct(value)
					: t('servisMetrike.odLimita', { v: fmtPct(value), limit: cores.format(limit) })
				: limit == null
					? fmtBytes(value)
					: `${fmtBytes(value)} / ${fmtBytes(limit)}`
	);
</script>

<div class="um" class:hot={pct != null && pct > 75}>
	{#if pct != null}<Meter value={pct} title={fmtPct(pct)} />{/if}
	<small>{text}</small>
</div>

<style>
	.um {
		display: grid;
		gap: 3px;
		min-width: 110px;
	}

	small {
		font-size: 11.5px;
		white-space: nowrap;
	}

	.hot small {
		color: var(--or2);
	}
</style>
