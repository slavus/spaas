<script lang="ts">
	import { api, describe, type ClusterKey, type KeyChange } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/** SSH ključevi klastera (cluster/ssh-keys/); promjena je commit i posao upisa na sve nodeove. */
	const NAME = /^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$/;

	let keys = $state<ClusterKey[] | null>(null);
	let error = $state<string | null>(null);
	let name = $state('');
	let key = $state('');
	let busy = $state(false);
	let result = $state<KeyChange | null>(null);
	let removing = $state<string | null>(null);

	$effect(() => {
		load();
	});

	async function load() {
		try {
			keys = await api.clusterKeys();
		} catch (e) {
			error = describe(e);
		}
	}

	async function run(call: () => Promise<KeyChange>) {
		busy = true;
		error = null;
		result = null;
		try {
			result = await call();
			toast(t('kljucevi.spremljeno', { commit: short(result.commit) }));
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	/** postojeće ime: zamjena opoziva stari ključ na svim nodeovima, pa traži potvrdu */
	let replacing = $state(false);

	function requestSave() {
		if (keys?.some((k) => k.name === name.trim())) replacing = true;
		else save();
	}

	async function save() {
		replacing = false;
		const n = name.trim();
		const k = key.trim();
		await run(() => api.putClusterKey(n, k));
		if (!error) {
			name = '';
			key = '';
		}
	}

	async function remove() {
		const n = removing;
		removing = null;
		if (n) await run(() => api.deleteClusterKey(n));
	}

	function abbrev(line: string): string {
		const parts = line.split(/\s+/);
		const blob = parts[1] ?? '';
		const tail = parts.slice(2).join(' ');
		return `${blob.slice(0, 14)}…${blob.slice(-8)}${tail ? ` ${tail}` : ''}`;
	}
</script>

<div class="gm">
	<div>
		<p class="mu intro">{t('kljucevi.opis')}</p>
		{#if keys}
			<table class="tight">
				<thead>
					<tr><th>{t('kljucevi.ime')}</th><th>{t('kljucevi.tip')}</th><th>{t('kljucevi.kljuc')}</th><th></th></tr>
				</thead>
				<tbody>
					{#each keys as k (k.name)}
						<tr>
							<td><b>{k.name}</b>{#if k.control} <Chip variant="dark">{t('kljucevi.kontroler')}</Chip>{/if}</td>
							<td class="mu">{k.type}{k.bits ? ` ${k.bits}` : ''}</td>
							<td class="mu key" title={k.key}>{abbrev(k.key)}</td>
							<td class="r">
								{#if !k.control}
									<button type="button" class="link" disabled={busy} onclick={() => (removing = k.name)}>{t('kljucevi.ukloni')}</button>
								{/if}
							</td>
						</tr>
					{:else}
						<tr><td colspan="4" class="mu">{t('kljucevi.nema')}</td></tr>
					{/each}
				</tbody>
			</table>
		{/if}
		{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
		{#if result}
			<div class="note info msg" role="status">
				{t('kljucevi.spremljeno', { commit: short(result.commit) })}
				{#if result.jobId}<a class="u" href="/jobs/{result.jobId}">{t('posao.otvori')}</a>{/if}
				{#if result.warnings?.length}
					<div><b>{t('kljucevi.upozorenja')}</b> {result.warnings.join(', ')}</div>
				{/if}
			</div>
		{/if}
	</div>

	<div class="add">
		<h3 class="s">{t('kljucevi.dodaj')}</h3>
		<div class="field">
			<label for="ck-name">{t('kljucevi.ime')}<small>{t('kljucevi.imeOpis')}</small></label>
			<input id="ck-name" type="text" spellcheck="false" autocomplete="off" bind:value={name} />
		</div>
		<div class="field">
			<label for="ck-key">{t('kljucevi.kljuc')}<small>{t('kljucevi.kljucOpis')}</small></label>
			<textarea id="ck-key" rows="4" spellcheck="false" bind:value={key}></textarea>
		</div>
		<div class="btns">
			<Btn variant="dark" disabled={busy || !NAME.test(name.trim()) || !key.trim()} onclick={requestSave}>{t('kljucevi.spremi')}</Btn>
		</div>
	</div>
</div>

<Confirm
	open={replacing}
	message={t('kljucevi.potvrdaZamjene', { ime: name.trim() })}
	confirmLabel={t('kljucevi.potvrdaZamjeneDa')}
	onconfirm={save}
	oncancel={() => (replacing = false)}
/>
<Confirm
	open={removing !== null}
	message={t('kljucevi.potvrdaUklanjanja', { ime: removing ?? '' })}
	confirmLabel={t('kljucevi.potvrdaUklanjanjaDa')}
	onconfirm={remove}
	oncancel={() => (removing = null)}
/>

<style>
	.intro {
		font-size: 12.5px;
		margin-bottom: 14px;
	}

	.key {
		font-size: 12px;
		word-break: break-all;
	}

	td :global(.chip) {
		margin-inline-start: 8px;
	}

	.r {
		text-align: end;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
	}

	.msg {
		margin-top: 14px;
	}

	.msg a {
		margin-inline-start: 8px;
	}

	.add {
		border-inline-start: 1px dashed var(--soft);
		padding-inline-start: 24px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 12px;
	}

	.add .field {
		grid-template-columns: 1fr;
	}

	textarea {
		font-size: 12px;
	}
</style>
