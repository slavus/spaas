<script lang="ts">
	import { t } from '#lib/i18n/t.ts';
	import { fmtBytes } from '#lib/metrics.ts';

	/**
	 * Putanje u direktoriju servisa na nodeu; nikad sadržaj, pa ni za .env. Uz metrike i veličine `_data` i lokalnih
	 * kopija backupa (du na nodeu, periodički).
	 */
	interface Props {
		paths: string[];
		/** bajtovi; null dok nisu izmjereni, undefined bez metrika */
		dataBytes?: number | null;
		backupBytes?: number | null;
	}

	let { paths, dataBytes, backupBytes }: Props = $props();

	const measured = $derived(dataBytes !== undefined || backupBytes !== undefined);
</script>

<h3 class="s">{t('servis.disk')}</h3>
<p class="mu desc">{t('servis.diskOpis')}</p>
<ul class="tree">
	{#each paths as p (p)}
		<li><code>{p}</code></li>
	{/each}
</ul>
{#if measured}
	<dl class="sizes">
		<dt>_data</dt>
		<dd data-testid="size-data">{dataBytes == null ? t('servisMetrike.nijeIzmjereno') : fmtBytes(dataBytes)}</dd>
		<dt>{t('servisMetrike.backupLokalno')}</dt>
		<dd data-testid="size-backup">{backupBytes == null ? t('servisMetrike.nijeIzmjereno') : fmtBytes(backupBytes)}</dd>
	</dl>
	<p class="mu note-du">{t('servisMetrike.izmjereno')}</p>
{/if}

<style>
	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	.tree {
		list-style: none;
		margin: 0;
		padding: 0;
		display: grid;
		gap: 4px;
		font-size: 13px;
	}

	.sizes {
		display: grid;
		grid-template-columns: auto 1fr;
		gap: 4px 14px;
		margin-top: 12px;
		font-size: 13px;
	}

	.sizes dt {
		color: var(--mu);
	}

	.note-du {
		font-size: 11.5px;
		margin-top: 6px;
	}
</style>
