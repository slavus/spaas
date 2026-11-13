<script lang="ts">
	import { t } from '../i18n/t';
	import { dismiss, toasts, type Toast } from '../toast.svelte';

	/**
	 * Obavijesti u kutu (mockup `.toasts`): `ok` i `warn` u `aria-live="polite"` regiji (čitač zaslona ih pročita
	 * kad dođe na red), greške kao `role="alert"` dok ih korisnik ne zatvori.
	 */
	const errors = $derived(toasts.list.filter((x) => x.kind === 'err'));
	const others = $derived(toasts.list.filter((x) => x.kind !== 'err'));
</script>

{#snippet item(x: Toast)}
	<div class="sh sm">
		<div class="toast {x.kind}">
			<div class="txt">
				<b>{x.title}</b>
				{#if x.detail}<span class="mu">{x.detail}</span>{/if}
			</div>
			<button type="button" class="x" aria-label={t('toast.zatvori')} onclick={() => dismiss(x.id)}>×</button>
		</div>
	</div>
{/snippet}

<div class="toasts" aria-label={t('toast.obavijesti')} role="region">
	{#each errors as x (x.id)}
		<div role="alert">{@render item(x)}</div>
	{/each}
	<div class="polite" role="status" aria-live="polite">
		{#each others as x (x.id)}
			{@render item(x)}
		{/each}
	</div>
</div>

<style>
	.toasts {
		position: fixed;
		inset-inline-end: 24px;
		inset-block-end: 24px;
		display: grid;
		gap: 14px;
		z-index: 60;
		max-width: calc(100vw - 48px);
	}

	.polite {
		display: grid;
		gap: 14px;
	}

	.toast {
		display: flex;
		align-items: start;
		gap: 10px;
		border: 2px solid var(--ink);
		border-inline-start-width: 6px;
		background: var(--white);
		padding: 10px 14px;
		font-size: 13px;
		min-width: 280px;
		max-width: 420px;
	}

	.toast.ok {
		border-inline-start-color: var(--ok);
	}

	.toast.warn {
		border-inline-start-color: var(--hi);
	}

	.toast.err {
		border-inline-start-color: var(--err);
	}

	.txt {
		flex: 1;
		min-width: 0;
		overflow-wrap: anywhere;
	}

	.txt b {
		display: block;
	}

	.x {
		background: none;
		border: 0;
		cursor: pointer;
		font: inherit;
		font-size: 16px;
		line-height: 1;
		color: var(--mu);
		padding: 0 2px;
	}

	.x:hover,
	.x:focus-visible {
		color: var(--ink);
	}
</style>
