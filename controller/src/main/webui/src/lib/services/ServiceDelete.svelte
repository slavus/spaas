<script lang="ts">
	import { goto } from '$app/navigation';
	import { can, canCluster, viewingAs } from '../access';
	import { api, describe } from '../api';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Deny from '../ui/Deny.svelte';
	import { portal } from '../ui/portal';

	/**
	 * Brisanje usklađenog servisa (kartica Postavke): potvrda upisom točnog imena, a posao (završni backup, down,
	 * commit, Caddy, premještanje _data) prati se na stranici posla. Traži `svc.delete`; bez njega je na mjestu
	 * okvira napomena „Nemaš pravo“.
	 */
	interface Props {
		service: string;
		/** node servisa: bez offsite cilja završni backup postoji samo tamo */
		node: string;
	}

	let { service, node }: Props = $props();

	let open = $state(false);
	/** false: offsite cilj nije postavljen; null: još nepoznato */
	let offsite = $state<boolean | null>(null);
	let confirmName = $state('');
	let busy = $state(false);
	let error = $state<string | null>(null);

	const canDelete = $derived(!busy && confirmName === service);

	function show() {
		confirmName = '';
		error = null;
		open = true;
		offsite = null;
		// cilj backupa čita samo cluster.settings; inače ostaje nepoznat
		if (!canCluster(session.me, 'cluster.settings')) return;
		api.backupTarget().then(
			(target) => (offsite = !!target?.url),
			() => (offsite = null)
		);
	}

	function close() {
		if (!busy) open = false;
	}

	async function remove() {
		busy = true;
		error = null;
		try {
			const r = await api.deleteService(service, confirmName);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (open && e.key === 'Escape') close();
	}

	function focusInput(node: HTMLInputElement) {
		node.focus();
	}
</script>

<svelte:window {onkeydown} />

{#if can(session.me, 'svc.delete', service)}
	<div class="sh">
		<fieldset class="danger">
			<legend>{t('servisBrisanje.legenda')}</legend>
			<p>{t('servisBrisanje.opis')}</p>
			<div class="foot">
				<Btn variant="danger" disabled={viewingAs(session.me)} onclick={show}>{t('servisBrisanje.obrisi')}</Btn>
			</div>
		</fieldset>
	</div>
{:else}
	<Deny perm="svc.delete" />
{/if}

{#if open}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="del-title">
				<h2 id="del-title">{t('servisBrisanje.naslov', { ime: service })}</h2>
				<ul class="mu steps">
					<li>{t('servisBrisanje.korakBackup')}</li>
					<li>{t('servisBrisanje.korakDown')}</li>
					<li>{t('servisBrisanje.korakGit', { ime: service })}</li>
					<li>{t('servisBrisanje.korakPodaci', { ime: service })}</li>
				</ul>
				{#if offsite === false}
					<div class="note warn local">{t('servisBrisanje.samoNaNodeu', { node })}</div>
				{/if}
				<label class="confirm" for="del-confirm">{t('servisBrisanje.upisi')} <b>{service}</b> {t('servisBrisanje.zaPotvrdu')}</label>
				<input
					id="del-confirm"
					type="text"
					autocomplete="off"
					spellcheck="false"
					aria-label={t('servisBrisanje.potvrdaPolje')}
					bind:value={confirmName}
					use:focusInput
				/>
				{#if error}<div class="note bad err" role="alert">{error}</div>{/if}
				<div class="btns">
					<Btn variant="danger" disabled={!canDelete} onclick={remove}
						>{busy ? t('servisBrisanje.pokrecem') : t('servisBrisanje.potvrdi')}</Btn
					>
					<Btn onclick={close}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	fieldset.danger {
		border: 2px solid var(--err);
		background: var(--white);
		padding: 16px 20px 18px;
		min-width: 0;
	}

	legend {
		color: var(--err);
		font-weight: 700;
		font-size: 15px;
		padding: 0 10px;
		margin-inline-start: -4px;
		background: var(--white);
	}

	p {
		font-size: 13px;
	}

	.foot {
		display: flex;
		justify-content: flex-end;
		margin-top: 12px;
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

	.steps {
		font-size: 12.5px;
		margin-block: 0 14px;
		margin-inline: 18px 0;
	}

	.local {
		font-size: 12.5px;
		margin-bottom: 12px;
	}

	.confirm {
		display: block;
		margin-bottom: 6px;
		font-size: 13px;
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
