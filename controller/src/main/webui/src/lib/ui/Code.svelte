<script lang="ts">
	import type { Snippet } from 'svelte';

	interface Props {
		title: string;
		meta?: string;
		/** Tekst bloka; uz `diff` redovi s + i - dobivaju boju. */
		text?: string;
		diff?: boolean;
		/** kontrole u zaglavlju bloka (desno, iza `meta`) */
		tools?: Snippet;
		children?: Snippet;
	}

	let { title, meta, text = '', diff = false, tools, children }: Props = $props();

	function kind(line: string): string {
		if (line.startsWith('+++') || line.startsWith('---')) return 'h';
		if (line.startsWith('+')) return 'p';
		if (line.startsWith('-')) return 'm';
		if (line.startsWith('@@') || line.startsWith('===') || line.startsWith('diff ')) return 'h';
		return '';
	}
</script>

<div class="code">
	<div class="fh">
		<span>{title}</span>
		{#if meta || tools}<span class="right">{#if meta}<span>{meta}</span>{/if}{@render tools?.()}</span>{/if}
	</div>
	{#if children}
		{@render children()}
	{:else if diff}
		<pre dir="ltr">{#each text.split('\n') as line, i (i)}<span class="dl {kind(line)}">{line || ' '}</span>{/each}</pre>
	{:else}
		<pre dir="ltr">{text}</pre>
	{/if}
</div>

<style>
	.code {
		background: var(--scr);
		color: var(--scrtx);
		border: 2px solid var(--ink);
		font-size: 12.5px;
		line-height: 1.7;
		min-width: 0;
	}

	.fh {
		padding: 8px 14px;
		border-bottom: 1px solid var(--scr2);
		color: var(--scrmu);
		display: flex;
		justify-content: space-between;
		gap: 12px;
	}

	.right {
		display: flex;
		gap: 14px;
		align-items: center;
	}

	pre {
		font: inherit;
		padding: 10px 14px;
		overflow: auto;
		white-space: pre;
		max-height: 640px;
	}

	.dl {
		display: block;
		margin: 0 -14px;
		padding: 0 14px;
	}

	.dl.m {
		background: rgba(214, 60, 60, 0.22);
		color: #ffb7b7;
	}

	.dl.p {
		background: rgba(79, 193, 166, 0.2);
		color: #a6f0d8;
	}

	.dl.h {
		color: var(--scrmu);
	}
</style>
