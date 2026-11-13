<script lang="ts">
	import type { Snippet } from 'svelte';

	interface Props {
		legend: string;
		sub?: string;
		foot?: Snippet;
		children?: Snippet;
		/** sidro za poveznicu (`#id`) */
		id?: string;
	}

	let { legend, sub, foot, children, id }: Props = $props();
</script>

<div class="sh" {id}>
	<fieldset class:with-foot={!!foot}>
		<legend>{legend}{#if sub}<span>{sub}</span>{/if}</legend>
		{@render children?.()}
		{#if foot}
			<div class="foot">{@render foot()}</div>
		{/if}
	</fieldset>
</div>

<style>
	fieldset {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 16px 20px 18px;
		min-width: 0;
	}

	fieldset.with-foot {
		padding-bottom: 0;
	}

	legend {
		font-weight: 700;
		font-size: 15px;
		padding: 0 10px;
		margin-inline-start: -4px;
		background: var(--white);
	}

	legend span {
		font-weight: 400;
		color: var(--mu);
		font-size: 12.5px;
		margin-inline-start: 6px;
	}

	.foot {
		margin: 16px -20px 0;
		background: var(--panel2);
		padding: 11px 20px;
		display: flex;
		justify-content: space-between;
		align-items: center;
		gap: 14px;
		font-size: 12.5px;
		color: var(--mu);
		border-top: 1px solid var(--soft);
	}
</style>
