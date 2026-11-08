<script lang="ts">
	import { goto } from '$app/navigation';
	import type { ServiceSummary } from './api';
	import { t } from './i18n/t';
	import Chip from './ui/Chip.svelte';
	import Led from './ui/Led.svelte';

	interface Props {
		services: ServiceSummary[];
	}

	let { services }: Props = $props();

	const led = { ok: 'ok', drift: 'drift', 'apply-failed': 'err' } as const;
	const chip = { ok: 'ghost', drift: 'drift', 'apply-failed': 'primary' } as const;
</script>

{#if services.length === 0}
	<p class="empty">{t('pregled.servisiPrazno')}</p>
{:else}
	<table class="tight">
		<thead>
			<tr>
				<th>{t('servisi.ime')}</th>
				<th>{t('servisi.node')}</th>
				<th>{t('servisi.domena')}</th>
				<th>{t('servisi.kontejneri')}</th>
				<th>{t('servisi.stanje')}</th>
			</tr>
		</thead>
		<tbody>
			{#each services as s (s.name)}
				<tr class="click" onclick={() => goto(`/services/${s.name}`)}>
					<td><Led state={led[s.state]} /> <a href="/services/{s.name}"><b>{s.name}</b></a></td>
					<td>{s.node}</td>
					<td>{#if s.domain}{s.domain}{:else}<span class="mu">{t('servisi.bezDomene')}</span>{/if}</td>
					<td class="ctrs">
						{#each s.containers as c (c.name)}<Chip variant="ghost">{c.name}</Chip>{/each}
					</td>
					<td><Chip variant={chip[s.state]}>{t(`stanje.${s.state}`)}</Chip></td>
				</tr>
			{/each}
		</tbody>
	</table>
{/if}

<style>
	.ctrs :global(.chip) {
		margin-right: 4px;
	}
</style>
