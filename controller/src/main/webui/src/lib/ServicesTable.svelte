<script lang="ts">
	import { goto } from '$app/navigation';
	import type { ServiceSummary } from './api';
	import { t } from './i18n/t';
	import { containerLabel, stateKey, teamOf, type StateKey } from './services/list';
	import { upgradeLabel } from './upgrade';
	import Chip from './ui/Chip.svelte';
	import Led from './ui/Led.svelte';

	interface Props {
		services: ServiceSummary[];
		/** popis je prazan zbog filtera (a ne zato što servisa nema) */
		filtered?: boolean;
	}

	let { services, filtered = false }: Props = $props();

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
	const chip: Partial<Record<StateKey, 'ghost' | 'drift' | 'primary'>> = {
		drift: 'drift',
		'apply-failed': 'primary',
		'backup-failed': 'primary',
		'backup-running': 'primary',
		stopped: 'ghost',
		degraded: 'drift',
		'not-applied': 'drift'
	};

	function label(s: ServiceSummary, k: StateKey): string {
		if (k === 'backup-running' && s.backupProgress != null) {
			return t('stanje.backup-running-pct', { n: s.backupProgress });
		}
		return t(`stanje.${k}`);
	}
</script>

{#if services.length === 0}
	{#if filtered}
		<p class="empty">{t('servisi.nemaRezultata')}</p>
	{:else}
		<p class="empty">{t('pregled.servisiPrazno')}</p>
	{/if}
{:else}
	<table class="tight">
		<thead>
			<tr>
				<th>{t('servisi.ime')}</th>
				<th>{t('servisi.kontejneri')}</th>
				<th>{t('servisi.node')}</th>
				<th>{t('servisi.domena')}</th>
				<th>{t('servisi.backup')}</th>
				<th>{t('servisi.stanje')}</th>
			</tr>
		</thead>
		<tbody>
			{#each services as s (s.name)}
				{@const k = stateKey(s)}
				<tr class="click" onclick={() => goto(`/services/${s.name}`)}>
					<td>
						<Led state={led[k]} /> <a href="/services/{s.name}"><b>{s.name}</b></a>
						{#if teamOf(s)}<span class="team" title={t('servisi.tim')}>{teamOf(s)}</span>{/if}
					</td>
					<td class="ctrs">
						{#each s.containers as c (c.name)}<Chip variant="ghost">{containerLabel(c, s.exposed)}</Chip>{/each}
					</td>
					<td>{s.node}</td>
					<td>{#if s.domain}{s.domain}{:else}<span class="mu">{t('servisi.bezDomene')}</span>{/if}</td>
					<td class="mu">{s.backupMode ?? '—'}</td>
					<td>
						{#if s.busy}
							<!-- dugotrajni posao (npr. „nadogradnja u tijeku“) je važniji od ostalih oznaka -->
							<Chip variant="primary">{s.busy}</Chip>
						{:else if chip[k]}
							<Chip variant={chip[k]}>{label(s, k)}</Chip>
						{:else if s.upgrade}
							<!-- kao u mockupu: nova verzija se ističe samo kad je servis inače u redu -->
							<Chip variant="dark">{upgradeLabel(s.upgrade)}</Chip>
						{:else}
							<span class="mu">{t('stanje.ok')}</span>
						{/if}
						{#if s.running}<span class="mu run" title={t('servisi.kontejneriRade')}>{s.running.up}/{s.running.total}</span>{/if}
					</td>
				</tr>
			{/each}
		</tbody>
	</table>
{/if}

<style>
	.ctrs :global(.chip) {
		margin-inline-end: 4px;
	}

	.run {
		font-size: 11.5px;
		margin-inline-start: 6px;
	}

	.team {
		font: 500 11px var(--mono);
		color: var(--mu);
		margin-inline-start: 6px;
	}
</style>
