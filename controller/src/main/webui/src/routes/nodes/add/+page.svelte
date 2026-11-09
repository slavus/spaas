<script lang="ts">
	import { api } from '#lib/api.ts';
	import { canSaveNode, nodeRequest, type NodeDraft } from '#lib/adopt.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import { refreshStatus } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let step = $state(1);
	let draft = $state<NodeDraft>({
		name: '',
		address: '',
		port: 22,
		user: 'root',
		fingerprint: '',
		fingerprintConfirmed: false,
		basePath: '/services'
	});

	let busy = $state(false);
	let error = $state<unknown>(null);
	let commit = $state<string | null>(null);

	const steps = [
		{ n: 1, title: 'noviNode.korak1', desc: 'noviNode.korak1Opis' },
		{ n: 2, title: 'noviNode.korak2', desc: 'noviNode.korak2Opis' },
		{ n: 3, title: 'noviNode.korak3', desc: 'noviNode.korak3Opis' },
		{ n: 4, title: 'noviNode.korak4', desc: 'noviNode.korak4Opis' }
	];

	async function probe() {
		busy = true;
		error = null;
		// novi otisak uvijek traži novu potvrdu
		draft.fingerprint = '';
		draft.fingerprintConfirmed = false;
		try {
			const r = await api.probeNode(draft.address.trim(), draft.port);
			draft.fingerprint = r.fingerprint;
			step = 2;
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	async function save() {
		busy = true;
		error = null;
		try {
			const r = await api.addNode(nodeRequest(draft));
			commit = r.commit;
			await refreshStatus();
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	function back() {
		error = null;
		step -= 1;
	}
</script>

<div class="ph">
	<div>
		<div class="crumb"><a class="u" href="/nodes">{t('noviNode.mrvice')}</a></div>
		<h1>{t('noviNode.naslov')}</h1>
	</div>
	<span class="sp"></span>
	<a class="u" href="/nodes">{t('noviNode.odustani')}</a>
</div>

<div class="wz">
	{#each steps as s (s.n)}
		<div class:on={step === s.n} class:done={step > s.n}><b>{t(s.title)}</b>{t(s.desc)}</div>
	{/each}
</div>

<div class="gm">
	<Panel legend={t(steps[step - 1].title)}>
		{#if step === 1}
			<div class="field">
				<label for="nn">{t('noviNode.ime')}<small>{t('noviNode.imeOpis')}</small></label>
				<input id="nn" type="text" autocomplete="off" bind:value={draft.name} />
			</div>
			<div class="field">
				<label for="na">{t('noviNode.adresa')}</label>
				<input id="na" type="text" autocomplete="off" placeholder="203.0.113.25" bind:value={draft.address} />
			</div>
			<div class="field two">
				<div>
					<label for="np">{t('noviNode.port')}</label>
					<input id="np" type="number" min="1" max="65535" bind:value={draft.port} />
				</div>
				<div>
					<label for="nu">{t('noviNode.korisnik')}</label>
					<input id="nu" type="text" autocomplete="off" bind:value={draft.user} />
				</div>
			</div>
			<div class="btns">
				<Btn variant="dark" disabled={busy || !draft.name.trim() || !draft.address.trim()} onclick={probe}
					>{busy ? t('noviNode.provjeravam') : t('noviNode.provjeri')}</Btn
				>
			</div>
		{:else if step === 2}
			<p class="mu desc">{t('noviNode.otisakOpis')}</p>
			<pre class="cmd">{t('noviNode.otisakNaredba')}</pre>
			<div class="fp" aria-label={t('noviNode.otisak')}>
				<small>{t('noviNode.otisak')} · {draft.address}:{draft.port}</small>
				<code>{draft.fingerprint}</code>
			</div>
			<label class="confirm">
				<input type="checkbox" bind:checked={draft.fingerprintConfirmed} />
				<span>{t('noviNode.otisakOdgovara')}</span>
			</label>
			<div class="note">{t('noviNode.otisakUpozorenje')}</div>
			<div class="btns">
				<Btn onclick={back}>{t('noviNode.natrag')}</Btn>
				<Btn variant="primary" disabled={!draft.fingerprintConfirmed} onclick={() => (step = 3)}
					>{t('noviNode.dalje')}</Btn
				>
			</div>
		{:else if step === 3}
			<div class="field">
				<label for="nb">{t('noviNode.putanja')}<small>{t('noviNode.putanjaOpis')}</small></label>
				<input id="nb" type="text" autocomplete="off" bind:value={draft.basePath} />
			</div>
			<div class="btns">
				<Btn onclick={back}>{t('noviNode.natrag')}</Btn>
				<Btn variant="primary" disabled={!draft.basePath.trim().startsWith('/')} onclick={() => (step = 4)}
					>{t('noviNode.dalje')}</Btn
				>
			</div>
		{:else}
			<dl class="dl2">
				<dt>{t('noviNode.ime')}</dt>
				<dd>{draft.name}</dd>
				<dt>{t('noviNode.adresa')}</dt>
				<dd>{draft.user}@{draft.address}:{draft.port}</dd>
				<dt>{t('noviNode.otisak')}</dt>
				<dd><code>{draft.fingerprint}</code></dd>
				<dt>{t('noviNode.putanja')}</dt>
				<dd>{draft.basePath}</dd>
			</dl>
			{#if commit}
				<div class="note info" role="status">{t('noviNode.spremljeno', { commit: short(commit) })}</div>
				<div class="btns">
					<Btn variant="dark" href="/nodes/{draft.name.trim()}">{t('noviNode.otvoriOtkrivanje')}</Btn>
				</div>
			{:else}
				<div class="btns">
					<Btn onclick={back} disabled={busy}>{t('noviNode.natrag')}</Btn>
					<Btn variant="primary" disabled={busy || !canSaveNode(draft)} onclick={save}
						>{busy ? t('noviNode.spremam') : t('noviNode.spremi')}</Btn
					>
				</div>
			{/if}
		{/if}
		<SaveFeedback result={null} {error} />
	</Panel>
	<div class="note info">{t('noviNode.pristupOpis')}</div>
</div>

<style>
	.two {
		display: grid;
		grid-template-columns: 140px 1fr;
		gap: 14px;
	}

	.two label {
		display: block;
		font-weight: 700;
		margin-bottom: 5px;
	}

	.btns {
		margin-top: 16px;
	}

	.desc {
		font-size: 12.5px;
	}

	.cmd {
		background: var(--scr);
		color: var(--scrtx);
		font: 12.5px/1.6 var(--mono);
		padding: 8px 12px;
		margin: 6px 0 16px;
		border: 2px solid var(--ink);
		overflow: auto;
	}

	.fp {
		border: 2px solid var(--ink);
		background: #fff;
		padding: 12px 14px;
		display: grid;
		gap: 4px;
	}

	.fp small {
		color: var(--mu);
		font-size: 11.5px;
	}

	.fp code {
		font-size: 16px;
		font-weight: 700;
		word-break: break-all;
		background: none;
		padding: 0;
	}

	.confirm {
		display: flex;
		gap: 10px;
		align-items: center;
		margin: 16px 0 12px;
		font-weight: 700;
		cursor: pointer;
	}

	.confirm input {
		width: 18px;
		height: 18px;
		accent-color: var(--ink);
	}

	.dl2 {
		display: grid;
		grid-template-columns: 170px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
		margin-bottom: 8px;
	}

	.dl2 dt {
		color: var(--mu);
	}

	.gm :global(fieldset .note) {
		margin-top: 14px;
	}
</style>
