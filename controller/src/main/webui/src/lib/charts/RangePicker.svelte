<script lang="ts">
	import { t } from '../i18n/t';
	import type { Range } from '../metrics';

	/** Izbor raspona grafova (gumbi u jednom retku iznad grafova). */
	interface Props {
		value: Range;
		options: Range[];
	}

	let { value = $bindable(), options }: Props = $props();
</script>

<div class="ranges" role="group" aria-label={t('graf.raspon')}>
	{#each options as r (r)}
		<button type="button" class:on={r === value} aria-pressed={r === value} onclick={() => (value = r)}>{r}</button>
	{/each}
</div>

<style>
	.ranges {
		display: inline-flex;
		border: 2px solid var(--ink);
		background: var(--white);
	}

	button {
		border: 0;
		border-inline-end: 1px solid var(--soft);
		background: none;
		padding: 4px 10px;
		font-size: 12.5px;
		cursor: pointer;
	}

	button:last-child {
		border-inline-end: 0;
	}

	button.on {
		background: var(--ink);
		color: #fff;
	}
</style>
