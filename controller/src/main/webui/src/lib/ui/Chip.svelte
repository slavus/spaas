<script lang="ts">
	import type { Snippet } from 'svelte';

	interface Props {
		variant?: 'default' | 'primary' | 'dark' | 'drift' | 'ok' | 'ghost';
		children: Snippet;
	}

	let { variant = 'default', children }: Props = $props();
</script>

<span class="chip {variant}">{@render children()}</span>

<style>
	.chip {
		font-size: 11.5px;
		padding: 2px 7px;
		border: 1.5px solid var(--ink);
		font-weight: 500;
		white-space: nowrap;
		display: inline-block;
		background: #fff;
	}

	.chip.primary {
		background: var(--or);
		color: #fff;
	}

	.chip.dark {
		background: var(--ink);
		color: #fff;
	}

	.chip.drift {
		background: var(--hi);
		color: #fff;
		border-color: #a8701e;
	}

	.chip.ok {
		background: var(--ok);
		color: #fff;
	}

	.chip.ghost {
		border-color: var(--soft);
		color: var(--mu);
		font-weight: 400;
	}
</style>
