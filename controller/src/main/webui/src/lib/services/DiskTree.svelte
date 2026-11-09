<script lang="ts">
	import { t } from '#lib/i18n/t.ts';

	/** Putanje u direktoriju servisa na nodeu; nikad sadržaj, pa ni za .env. */
	interface Props {
		paths: string[];
	}

	let { paths }: Props = $props();
</script>

<h3 class="s">{t('servis.disk')}</h3>
<p class="mu desc">{t('servis.diskOpis')}</p>
<ul class="tree">
	{#each paths as p (p)}
		<li><code>{p}</code></li>
	{/each}
</ul>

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
</style>
