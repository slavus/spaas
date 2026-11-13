<script lang="ts">
	/** Klizač samo za vrijednosti koje se podešavaju; oznaka prati ručku, ispod su crtice. */
	interface Props {
		value: number;
		min?: number;
		max?: number;
		step?: number;
		label?: string;
		disabled?: boolean;
		ariaLabel?: string;
	}

	let {
		value = $bindable(),
		min = 0,
		max = 100,
		step = 1,
		label,
		disabled = false,
		ariaLabel
	}: Props = $props();

	const pct = $derived(max > min ? ((value - min) / (max - min)) * 100 : 0);
</script>

<div class="rng" dir="ltr">
	<span class="tip" style:left="{pct}%">{label ?? value}</span>
	<input
		type="range"
		{min}
		{max}
		{step}
		{disabled}
		aria-label={ariaLabel}
		bind:value
		style:--p="{pct}%"
	/>
	<div class="ticks"></div>
</div>

<style>
	.rng {
		position: relative;
		padding-top: 24px;
	}

	.tip {
		position: absolute;
		top: 0;
		transform: translateX(-50%);
		background: var(--ink);
		color: #fff;
		font-size: 10.5px;
		padding: 1px 6px;
		white-space: nowrap;
		pointer-events: none;
	}

	input[type='range'] {
		-webkit-appearance: none;
		appearance: none;
		width: 100%;
		height: 16px;
		border: 2px solid var(--ink);
		background:
			linear-gradient(var(--ink), var(--ink)) 0 / var(--p, 50%) 100% no-repeat,
			#fff;
		cursor: pointer;
	}

	input[type='range']::-webkit-slider-thumb {
		-webkit-appearance: none;
		width: 14px;
		height: 28px;
		border: 2px solid var(--ink);
		background: #fff;
		background-image: linear-gradient(
			90deg,
			transparent 3px,
			var(--ink) 3px 4px,
			transparent 4px 6px,
			var(--ink) 6px 7px,
			transparent 7px
		);
		cursor: ew-resize;
	}

	input[type='range']::-moz-range-thumb {
		width: 10px;
		height: 24px;
		border: 2px solid var(--ink);
		border-radius: 0;
		background: #fff;
	}

	input[type='range'][disabled] {
		opacity: 0.45;
		cursor: not-allowed;
	}

	.ticks {
		height: 7px;
		margin-top: 3px;
		background: repeating-linear-gradient(90deg, var(--mu) 0 1px, transparent 1px 10%);
		opacity: 0.55;
	}
</style>
