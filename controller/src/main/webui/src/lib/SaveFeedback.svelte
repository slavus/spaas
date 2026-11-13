<script lang="ts">
	import { ApiError, ConflictError, ForbiddenError, ValidationError, type SaveResponse } from './api';
	import { apiMessage, codeText } from './errorInfo';
	import { short } from './format';
	import { t } from './i18n/t';

	/** Ishod spremanja servisa: 403 (poruka kontrolera, bez preusmjeravanja), 409, 422, pad primjene ili uspjeh. */
	interface Props {
		result: SaveResponse | null;
		error: unknown;
	}

	let { result, error }: Props = $props();

	/** prevedena poruka poslužitelja (izvorna hrvatska ide u `detail`) */
	const msg = $derived(error instanceof ApiError ? apiMessage(error) : null);
</script>

{#snippet detail(text: string | null)}{#if text}<small class="mu src">{text}</small>{/if}{/snippet}


{#if error instanceof ForbiddenError}
	<div class="note bad" role="alert">{msg?.text}{@render detail(msg?.detail ?? null)}</div>
{:else if error instanceof ConflictError && error.busy}
	<div class="note bad" role="alert"><b>{t('greska.zauzet')}</b>{msg?.text}{@render detail(msg?.detail ?? null)}</div>
{:else if error instanceof ConflictError}
	<div class="note bad" role="alert">{t('greska.konflikt')}</div>
{:else if error instanceof ValidationError}
	<div class="note bad" role="alert">
		<b>{t('spremanje.krsenja')}</b>
		{#if error.violations.length > 0}
			<ul>
				{#each error.violations as v, i (i)}
					{@const tr = codeText(v.code)}
					<li><code>{v.container ?? t('spremanje.cijeliServis')}</code> {tr ?? v.message}{@render detail(tr ? v.message : null)}</li>
				{/each}
			</ul>
		{:else}
			{msg?.text}{@render detail(msg?.detail ?? null)}
		{/if}
	</div>
{:else if error}
	<div class="note bad" role="alert">
		{t('greska.opcenito', { poruka: msg?.text ?? (error instanceof Error ? error.message : String(error)) })}{@render detail(msg?.detail ?? null)}
	</div>
{:else if result?.applyError}
	<div class="note" role="alert">
		<b>{t('spremanje.primjenaPala', { commit: short(result.commit) })}</b>
		<pre>{result.applyError}</pre>
	</div>
{:else if result}
	<div class="note info" role="status">
		{result.applied
			? t('spremanje.uspjeh', { commit: short(result.commit) })
			: t('spremanje.uspjehBezPrimjene', { commit: short(result.commit) })}
	</div>
{/if}
{#if result && !error}
	{#each result.warnings ?? [] as w (w.code)}
		<div class="note">{w.message}</div>
	{/each}
{/if}

<style>
	.src {
		display: block;
		margin-block-start: 2px;
	}
</style>
