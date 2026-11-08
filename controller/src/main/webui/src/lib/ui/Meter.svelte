<script lang="ts">
	/** Očitanje (traka bez ručke): nije kontrola, pa nema role="slider" ni inputa. */
	interface Props {
		value: number;
		max?: number;
		large?: boolean;
		title?: string;
	}

	let { value, max = 100, large = false, title }: Props = $props();

	const pct = $derived(Math.max(0, Math.min(100, max > 0 ? (value / max) * 100 : 0)));
</script>

<div class="meter" class:hot={pct > 75} class:lg={large} {title}>
	<i style:width="{pct}%"></i>
</div>

<style>
	.meter {
		height: 10px;
		border: 1.5px solid var(--ink);
		background: #fff;
		position: relative;
		min-width: 60px;
	}

	.meter i {
		position: absolute;
		inset: 0 auto 0 0;
		background: repeating-linear-gradient(90deg, var(--ink) 0 3px, transparent 3px 5px);
	}

	.meter.hot i {
		background: repeating-linear-gradient(90deg, var(--or) 0 3px, transparent 3px 5px);
	}

	.meter.lg {
		height: 14px;
		border-width: 2px;
	}
</style>
