<script lang="ts">
	import { canCluster } from '#lib/access.ts';
	import { api } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';

	/**
	 * Crveni banner na Pregledu (samo uz `cluster.settings`): klaster nema recovery ključ, pa se backup kontrolera
	 * nakon gubitka gatewaya ne može vratiti.
	 */
	let missing = $state(false);
	const allowed = $derived(canCluster(session.me, 'cluster.settings'));

	$effect(() => {
		if (!allowed) {
			missing = false;
			return;
		}
		api
			.controllerBackup()
			.then((s) => (missing = s.recoveryKeys === 0))
			.catch(() => (missing = false));
	});
</script>

{#if allowed && missing}
	<div class="note bad banner" role="alert" data-testid="bez-recovery-kljuca">
		{t('kontrolerBackup.bezRecovery')}
		<a class="u" href="/settings/secrets">{t('kontrolerBackup.dodajRecovery')}</a>
	</div>
{/if}

<style>
	.banner {
		margin-bottom: 18px;
	}
</style>
