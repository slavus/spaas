<script lang="ts">
	import type { LastBackup } from '#lib/api.ts';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';

	/** Zadnji backup nije uspio: poruka greške i poveznica na karticu Backup. */
	interface Props {
		lastBackup: LastBackup;
	}

	let { lastBackup }: Props = $props();
</script>

<div class="note bad bb" role="alert">
	<b>{t('backupBanner.naslov')}</b>
	<span class="mu">{t('backupBanner.vrijeme', { kada: when(lastBackup.ts) })}</span>
	<p>{lastBackup.error?.trim() || t('backupBanner.bezPoruke')}</p>
	<a class="u" href="?tab=backup">{t('backupBanner.otvori')}</a>
</div>

<style>
	.bb {
		margin-bottom: 18px;
	}

	.bb p {
		margin: 6px 0;
		white-space: pre-wrap;
	}
</style>
