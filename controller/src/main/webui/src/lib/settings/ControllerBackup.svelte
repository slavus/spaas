<script lang="ts">
	import { api, describe, type ControllerBackupStatus } from '#lib/api.ts';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/** Backup kontrolera (baza i ključevi) u Postavke → Backup: zadnji uspjeh, greška, „Back up now“. */
	let status = $state<ControllerBackupStatus | null>(null);
	let error = $state<string | null>(null);
	let busy = $state(false);
	let jobId = $state<string | null>(null);

	$effect(() => {
		load();
	});

	async function load() {
		try {
			status = await api.controllerBackup();
			error = null;
		} catch (e) {
			error = describe(e);
		}
	}

	async function run() {
		busy = true;
		error = null;
		try {
			jobId = (await api.runControllerBackup()).jobId;
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	const canRun = $derived(!!status && status.unavailableCode == null && !status.running && !busy);
</script>

<Panel legend={t('kontrolerBackup.naslov')}>
	<p class="mu small">{t('kontrolerBackup.opis')}</p>
	{#if status}
		{#if status.unavailableCode}
			<div class="note" role="note" data-testid="kb-iskljucen">{t(`greska.kod.${status.unavailableCode}`)}</div>
		{/if}
		<dl class="kv">
			<dt>{t('kontrolerBackup.zadnjiUspjeh')}</dt>
			<dd>{status.lastSuccess ? when(status.lastSuccess) : t('kontrolerBackup.nikad')}</dd>
			<dt>{t('kontrolerBackup.snimka')}</dt>
			<dd><code>{status.snapshotId ? status.snapshotId.slice(0, 8) : '–'}</code></dd>
			{#if status.nextRun}
				<dt>{t('kontrolerBackup.sljedeci')}</dt>
				<dd>{when(status.nextRun)}</dd>
			{/if}
		</dl>
		{#if status.errorCode}
			<div class="note bad" role="alert" data-testid="kb-greska">
				{t('kontrolerBackup.greska', {
					vrijeme: when(status.lastAttempt),
					poruka: t(`greska.kod.${status.errorCode}`)
				})}
				{#if status.errorDetail}<br /><code>{status.errorDetail}</code>{/if}
			</div>
		{/if}
		{#if status.recoveryKeys === 0}
			<div class="note bad" role="alert" data-testid="kb-bez-recovery">
				{t('kontrolerBackup.bezRecovery')}
				<a class="u" href="/settings/secrets">{t('kontrolerBackup.dodajRecovery')}</a>
			</div>
		{/if}
	{/if}
	{#if error}<div class="note bad" role="alert">{error}</div>{/if}
	{#snippet foot()}
		<span
			>{#if jobId}<a class="u" href="/jobs/{jobId}">{t('posao.otvori')}</a>{/if}</span
		>
		<Btn variant="dark" disabled={!canRun} onclick={run}
			>{status?.running || busy ? t('kontrolerBackup.radi') : t('kontrolerBackup.pokreni')}</Btn
		>
	{/snippet}
</Panel>

<style>
	.kv {
		display: grid;
		grid-template-columns: max-content 1fr;
		gap: 4px 14px;
		margin: 10px 0;
		font-size: 12.5px;
	}

	.kv dt {
		color: var(--mu, inherit);
	}

	.kv dd {
		margin: 0;
	}
</style>
