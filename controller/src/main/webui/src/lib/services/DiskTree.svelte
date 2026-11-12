<script lang="ts">
	import { t } from '#lib/i18n/t.ts';
	import { ageMinutes, fmtBytes } from '#lib/metrics.ts';

	/**
	 * Putanje u direktoriju servisa na nodeu; nikad sadržaj, pa ni za .env. Uz metrike i veličine `_data` i lokalnih
	 * kopija backupa (du na nodeu, periodički).
	 */
	interface Props {
		paths: string[];
		/** bajtovi; null dok nisu izmjereni, undefined bez metrika */
		dataBytes?: number | null;
		backupBytes?: number | null;
		/** zadnje mjerenje (epoch s) */
		duTs?: number | null;
	}

	let { paths, dataBytes, backupBytes, duTs }: Props = $props();

	/** du radi svakih 30 min; starije od 2 h znači da mjerenje zapinje */
	const STALE_MIN = 120;
	const age = $derived(ageMinutes(duTs));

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
	<p class="mu note-du" class:stale={age != null && age > STALE_MIN} data-testid="du-age">
		{#if age == null}{t('servisMetrike.izmjereno')}
		{:else if age > STALE_MIN}{t('servisMetrike.izmjerenoStaro', { n: Math.round(age / 60) })}
		{:else}{t('servisMetrike.izmjerenoPrije', { n: age })}{/if}
	</p>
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

	.note-du.stale {
		color: var(--or2);
	}
</style>
