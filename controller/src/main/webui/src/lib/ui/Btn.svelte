<script lang="ts">
	import type { Snippet } from 'svelte';

	interface Props {
		variant?: 'default' | 'primary' | 'dark' | 'danger';
		type?: 'button' | 'submit';
		href?: string;
		disabled?: boolean;
		onclick?: (e: MouseEvent) => void;
		children: Snippet;
	}

	let { variant = 'default', type = 'button', href, disabled = false, onclick, children }: Props = $props();
</script>

<span class="sh sm wrap" class:dis={disabled}>
	{#if href && !disabled}
		<a class="btn {variant}" {href}>{@render children()}</a>
	{:else}
		<button class="btn {variant}" {type} {disabled} {onclick}>{@render children()}</button>
	{/if}
</span>

<style>
	.wrap {
		display: inline-block;
		/* u gridu se ne razvlači, inače sjena ide preko cijelog retka */
		justify-self: start;
	}

	.wrap.dis {
		opacity: 0.4;
	}

	.btn {
		font: 700 13.5px var(--mono);
		padding: 8px 14px;
		border: 2px solid var(--ink);
		background: var(--white);
		color: var(--ink);
		display: inline-block;
		cursor: pointer;
		white-space: nowrap;
	}

	.btn:hover {
		background: #fff;
	}

	.btn:active {
		transform: translate(2px, 2px);
	}

	.btn.primary {
		background: var(--or);
		color: #fff;
	}

	.btn.dark {
		background: var(--ink);
		color: #fff;
	}

	.btn.danger {
		color: var(--err);
		border-color: var(--err);
	}

	.btn[disabled] {
		pointer-events: none;
	}
</style>
