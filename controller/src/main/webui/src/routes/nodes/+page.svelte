<script lang="ts">
	import { api, describe, type NodeSummary } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let nodes = $state<NodeSummary[] | null>(null);
	let error = $state<string | null>(null);

	$effect(() => {
		load();
	});

	async function load() {
		error = null;
		try {
			nodes = await api.nodes();
		} catch (e) {
			error = describe(e);
		}
	}
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('nodeovi.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('nodeovi.naslov')}</h1>
	</div>
	{#if nodes}<div class="meta">{t('nodeovi.meta', { n: nodes.length })}</div>{/if}
	<span class="sp"></span>
	<div class="btns"><Btn variant="dark" href="/nodes/add">{t('nodeovi.dodaj')}</Btn></div>
</div>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{:else if nodes}
	<Panel legend={t('nodeovi.svi')}>
		{#if nodes.length === 0}
			<p class="empty">{t('nodeovi.prazno')}</p>
		{:else}
			<table>
				<thead>
					<tr>
						<th>{t('nodeovi.ime')}</th>
						<th>{t('nodeovi.adresa')}</th>
						<th>{t('nodeovi.putanja')}</th>
						<th>{t('nodeovi.servisi')}</th>
						<th></th>
					</tr>
				</thead>
				<tbody>
					{#each nodes as n (n.name)}
						<tr>
							<td>
								<a href="/nodes/{n.name}"><b>{n.name}</b></a>
								{#if n.edge}<Chip variant="ghost">edge</Chip>{/if}
							</td>
							<td>{n.address}</td>
							<td class="mu">{n.basePath ?? '/services'}</td>
							<td>
								{#each n.services as s, i (s)}{#if i > 0}, {/if}<a class="u" href="/services/{s}">{s}</a>{:else}<span
										class="mu">0</span
									>{/each}
							</td>
							<td class="r"><a class="u" href="/nodes/{n.name}">{t('nodeovi.otkrivanje')}</a></td>
						</tr>
					{/each}
				</tbody>
			</table>
		{/if}
	</Panel>
{/if}

<style>
	td :global(.chip) {
		margin-left: 6px;
	}

	.r {
		text-align: right;
	}
</style>
