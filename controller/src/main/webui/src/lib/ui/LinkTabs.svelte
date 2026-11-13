<script lang="ts">
	import type { Snippet } from 'svelte';

	/** Kartice kao poveznice (URL nosi karticu, pa se može dijeliti i vratiti natrag); izgled kao Tabs. */
	interface Tab {
		href: string;
		label: string;
		/** npr. broj ažuriranja ili (!) za odstupanje */
		badge?: string | null;
		/** badge je upozorenje (narančast) */
		hot?: boolean;
	}

	interface Props {
		tabs: Tab[];
		active: string;
		children: Snippet;
	}

	let { tabs, active, children }: Props = $props();
</script>

<nav class="tabs">
	{#each tabs as tab (tab.href)}
		<a href={tab.href} class:on={tab.href === active} aria-current={tab.href === active ? 'page' : undefined}
			>{tab.label}{#if tab.badge}<span class="badge" class:hot={tab.hot}>{tab.badge}</span>{/if}</a
		>
	{/each}
</nav>
<div class="sh">
	<div class="tabbody">{@render children()}</div>
</div>

<style>
	.tabs {
		display: flex;
		margin-bottom: -2px;
		position: relative;
		z-index: 2;
		flex-wrap: wrap;
	}

	.tabs a {
		border: 2px solid var(--ink);
		border-bottom: 0;
		padding: 8px 15px;
		background: #d3d8de;
		font-weight: 500;
		margin-inline-end: -2px;
		color: var(--mu);
		display: inline-flex;
		align-items: center;
		gap: 7px;
	}

	.tabs a:hover {
		color: var(--ink);
	}

	.tabs a.on {
		background: var(--white);
		color: var(--ink);
		padding-bottom: 10px;
	}

	.badge {
		font-size: 11px;
		line-height: 1;
		padding: 2px 5px;
		border: 1.5px solid currentColor;
		font-weight: 700;
	}

	.badge.hot {
		background: var(--or);
		border-color: var(--or);
		color: #fff;
	}

	.tabbody {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px;
	}
</style>
