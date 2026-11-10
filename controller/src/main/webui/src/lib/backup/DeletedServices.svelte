<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe, type DeletedService } from '../api';
	import { day, when } from '../format';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Panel from '../ui/Panel.svelte';
	import { portal } from '../ui/portal';

	/**
	 * Obrisani servisi na stranici Backupi: završna snimka se čuva do datuma, a nakon njega se backup može trajno
	 * obrisati (upis imena; premješteni podaci final-*-data samo uz posebnu potvrdu).
	 */
	let rows = $state<DeletedService[]>([]);
	let loadError = $state<string | null>(null);

	let target = $state<DeletedService | null>(null);
	let confirmName = $state('');
	let includeData = $state(false);
	let confirmData = $state('');
	let busy = $state(false);
	let error = $state<string | null>(null);

	const canPurge = $derived(
		target !== null &&
			!busy &&
			confirmName === target.service &&
			(!includeData || confirmData === target.service)
	);

	$effect(() => {
		api.deletedServices().then(
			(r) => (rows = r),
			(e) => (loadError = describe(e))
		);
	});

	function open(row: DeletedService) {
		target = row;
		confirmName = '';
		includeData = false;
		confirmData = '';
		error = null;
	}

	function close() {
		if (!busy) target = null;
	}

	async function purge() {
		if (!target) return;
		busy = true;
		error = null;
		try {
			const r = await api.purgeDeleted(target.service, {
				confirmName,
				includeData,
				...(includeData ? { confirmData } : {})
			});
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (target && e.key === 'Escape') close();
	}
</script>

<svelte:window {onkeydown} />

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
{:else if rows.length > 0}
	<Panel legend={t('obrisani.naslov')} sub={t('obrisani.podnaslov')}>
		<table class="tight">
			<thead>
				<tr>
					<th>{t('obrisani.servis')}</th>
					<th>{t('obrisani.node')}</th>
					<th>{t('obrisani.zavrsna')}</th>
					<th>{t('obrisani.stanje')}</th>
					<th></th>
				</tr>
			</thead>
			<tbody>
				{#each rows as r (r.service)}
					<tr>
						<td><b>{r.service}</b></td>
						<td>{r.node}</td>
						<td><time datetime={r.finalTs}>{when(r.finalTs)}</time>{#if !r.repository}<span class="mu">
									· {t('obrisani.samoLokalno')}</span
								>{/if}</td>
						<td>
							{#if r.purgeable}{t('obrisani.spremno')}{:else}{t('obrisani.cuvaSeDo', { datum: day(r.keepUntil) })}{/if}
						</td>
						<td class="act">
							{#if r.purgeable}<Btn variant="danger" onclick={() => open(r)}>{t('obrisani.trajnoObrisi')}</Btn>{/if}
						</td>
					</tr>
				{/each}
			</tbody>
		</table>
	</Panel>
{/if}

{#if target}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="purge-title">
				<h2 id="purge-title">{t('obrisani.dijalog', { ime: target.service })}</h2>
				<p class="mu">{t('obrisani.opis', { ime: target.service })}</p>
				<label class="confirm" for="purge-confirm">{t('obrisani.upisi', { ime: target.service })}</label>
				<input
					id="purge-confirm"
					type="text"
					autocomplete="off"
					spellcheck="false"
					aria-label={t('obrisani.potvrdaPolje')}
					bind:value={confirmName}
				/>
				<label class="check">
					<input type="checkbox" bind:checked={includeData} />
					<span>{t('obrisani.iPodaci', { ime: target.service })}</span>
				</label>
				{#if includeData}
					<label class="confirm" for="purge-data">{t('obrisani.upisiPodaci', { ime: target.service })}</label>
					<input
						id="purge-data"
						type="text"
						autocomplete="off"
						spellcheck="false"
						aria-label={t('obrisani.potvrdaPodaci')}
						bind:value={confirmData}
					/>
				{/if}
				{#if error}<div class="note bad err" role="alert">{error}</div>{/if}
				<div class="btns">
					<Btn variant="danger" disabled={!canPurge} onclick={purge}
						>{busy ? t('obrisani.pokrecem') : t('obrisani.potvrdi')}</Btn
					>
					<Btn onclick={close}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	.act {
		text-align: right;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 50;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
	}

	.wrap {
		max-width: 520px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
	}

	h2 {
		font: 600 24px/1.1 var(--cond);
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	p {
		font-size: 12.5px;
		margin-bottom: 12px;
	}

	.confirm {
		display: block;
		margin: 10px 0 6px;
		font-size: 13px;
	}

	.check {
		display: flex;
		align-items: center;
		gap: 6px;
		margin-top: 12px;
		font-size: 12.5px;
	}

	.err {
		margin-top: 12px;
	}

	.btns {
		display: flex;
		gap: 12px;
		margin-top: 16px;
		flex-wrap: wrap;
	}
</style>
