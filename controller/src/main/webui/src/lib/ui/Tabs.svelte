<script lang="ts">
	import type { Snippet } from 'svelte';

	interface Tab {
		id: string;
		label: string;
	}

	interface Props {
		tabs: Tab[];
		active: string;
		children: Snippet;
	}

	let { tabs, active = $bindable(), children }: Props = $props();
</script>

<div class="tabs" role="tablist">
	{#each tabs as tab (tab.id)}
		<button
			type="button"
			role="tab"
			aria-selected={tab.id === active}
			class:on={tab.id === active}
			onclick={() => (active = tab.id)}>{tab.label}</button
		>
	{/each}
</div>
<div class="sh">
	<div class="tabbody" role="tabpanel">{@render children()}</div>
</div>

<style>
	.tabs {
		display: flex;
		margin-bottom: -2px;
		position: relative;
		z-index: 2;
		flex-wrap: wrap;
	}

	.tabs button {
		border: 2px solid var(--ink);
		border-bottom: 0;
		padding: 8px 15px;
		background: #d3d8de;
		font-weight: 500;
		margin-inline-end: -2px;
		color: var(--mu);
		cursor: pointer;
	}

	.tabs button:hover {
		color: var(--ink);
	}

	.tabs button.on {
		background: var(--white);
		color: var(--ink);
		padding-bottom: 10px;
	}

	.tabbody {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px;
	}
</style>
