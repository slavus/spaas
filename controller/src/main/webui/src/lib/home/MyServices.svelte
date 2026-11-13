<script lang="ts">
	import type { BackupSummary, ServiceSummary } from '../api';
	import { when } from '../format';
	import { t } from '../i18n/t';
	import { stateKey, type StateKey } from '../services/list';
	import Led from '../ui/Led.svelte';

	/**
	 * „Moji servisi“ na Pregledu za korisnika bez `node.view` na klasteru (mockup `vHome`): kartica po vidljivom
	 * servisu sa stanjem, zadnjim backupom i poveznicom. Popis servisa i backupa kontroler već filtrira po pravima.
	 */
	interface Props {
		services: ServiceSummary[];
		backups: BackupSummary[];
	}

	let { services, backups }: Props = $props();

	const byService = $derived(new Map(backups.map((b) => [b.service, b])));

	const led: Record<StateKey, 'ok' | 'drift' | 'err' | 'warn' | 'off'> = {
		ok: 'ok',
		drift: 'drift',
		'apply-failed': 'err',
		'backup-failed': 'warn',
		'backup-running': 'ok',
		degraded: 'warn',
		stopped: 'off',
		'not-applied': 'drift'
	};

	function backupText(s: ServiceSummary): string {
		const b = byService.get(s.name);
		if (b?.lastStatus === 'failed') return t('mojiServisi.backupNijeUspio', { kada: when(b.lastTs) });
		if (b?.lastOkTs) return t('mojiServisi.zadnjiBackup', { kada: when(b.lastOkTs) });
		return t('mojiServisi.bezBackupa');
	}
</script>

{#if services.length === 0}
	<p class="empty">{t('mojiServisi.prazno')}</p>
{:else}
	<div class="cards">
		{#each services as s (s.name)}
			{@const k = stateKey(s)}
			<a class="card sh" href="/services/{s.name}">
				<span class="top">
					<Led state={led[k]} title={t(`stanje.${k}`)} />
					<b>{s.name}</b>
					<span class="st" class:bad={k !== 'ok'}>{t(`stanje.${k}`)}</span>
				</span>
				<span class="dom">{s.domain ?? t('mojiServisi.interni')}</span>
				<span class="mu small">{s.containers.map((c) => c.name).join(', ')}</span>
				<span class="mu small">{backupText(s)}</span>
			</a>
		{/each}
	</div>
{/if}

<style>
	.cards {
		display: grid;
		grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
		gap: 14px;
	}

	.card {
		display: grid;
		gap: 6px;
		padding: 12px 14px;
		border: 2px solid var(--ink);
		background: var(--white);
		color: var(--ink);
	}

	.card:hover {
		border-color: var(--or2);
	}

	.top {
		display: flex;
		align-items: center;
		gap: 8px;
	}

	.st {
		margin-inline-start: auto;
		font-size: 12px;
		color: var(--mu);
	}

	.st.bad {
		color: var(--or2);
	}

	.dom {
		font-size: 13px;
	}

	.small {
		font-size: 12px;
	}
</style>
