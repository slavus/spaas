<script lang="ts">
	import { api, describe, type RegistryView } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * Registryji imageova: host, oznaka insecure i ima li spremljenih vjerodajnica. Lozinka se samo upisuje: kontroler
	 * je nikad ne vraća, a polje se nakon spremanja prazni.
	 */
	let list = $state<RegistryView[] | null>(null);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);
	/** null: obrazac zatvoren; '' novi registry; inače host koji se uređuje */
	let editing = $state<string | null>(null);
	let host = $state('');
	let username = $state('');
	let password = $state('');
	let insecure = $state(false);
	let removing = $state<string | null>(null);
	let removingCreds = $state<string | null>(null);
	/** insecure registry ne smije imati spremljene vjerodajnice (kontroler ih takvom nikad ne šalje) */
	let storedCreds = $derived(editing ? (list?.find((r) => r.host === editing)?.hasCredentials ?? false) : false);
	let blockedByCreds = $derived(insecure && storedCreds);

	$effect(() => {
		load();
	});

	async function load() {
		try {
			list = await api.registries();
		} catch (e) {
			error = describe(e);
		}
	}

	function open(r: RegistryView | null) {
		message = null;
		error = null;
		editing = r ? r.host : '';
		host = r ? r.host : '';
		username = '';
		password = '';
		insecure = r ? r.insecure : false;
	}

	function close() {
		editing = null;
		host = '';
		username = '';
		password = '';
		insecure = false;
	}

	async function save() {
		const target = editing || host.trim();
		if (!target) return;
		busy = true;
		error = null;
		message = null;
		try {
			const r = await api.putRegistry(
				target,
				insecure ? { username: '', password: '', insecure } : { username: username.trim(), password, insecure }
			);
			message = t('registryji.spremljeno', { commit: short(r.commit) });
			toast(message);
			close();
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			// lozinka ne ostaje u stanju stranice ni kad spremanje ne uspije
			password = '';
			busy = false;
		}
	}

	async function removeCreds() {
		const target = removingCreds;
		removingCreds = null;
		if (!target) return;
		busy = true;
		error = null;
		message = null;
		try {
			const r = await api.deleteRegistryCredentials(target);
			message = t('registryji.vjerodajniceUklonjene', { commit: short(r.commit) });
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function remove() {
		const target = removing;
		removing = null;
		if (!target) return;
		busy = true;
		error = null;
		message = null;
		try {
			const r = await api.deleteRegistry(target);
			message = t('registryji.obrisano', { commit: short(r.commit) });
			if (editing === target) close();
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

<h3 class="s">{t('registryji.naslov')}</h3>
<p class="mu intro">{t('registryji.opis')}</p>

{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
{#if message}<div class="note info msg" role="status">{message}</div>{/if}

{#if list}
	{#if list.length}
		<table class="tight">
			<thead>
				<tr>
					<th>{t('registryji.host')}</th>
					<th>{t('registryji.vjerodajnice')}</th>
					<th></th>
				</tr>
			</thead>
			<tbody>
				{#each list as r (r.host)}
					<tr>
						<td>
							<b>{r.host}</b>
							{#if r.insecure}<Chip variant="drift">{t('registryji.insecureOznaka')}</Chip>{/if}
						</td>
						<td>
							{#if r.hasCredentials}{t('registryji.imaVjerodajnice')}{:else}<span class="mu">{t('registryji.nemaVjerodajnica')}</span>{/if}
						</td>
						<td class="act">
							<button type="button" class="link" disabled={busy} onclick={() => open(r)}>{t('registryji.uredi')}</button>
							{#if r.hasCredentials}
								<button type="button" class="link" disabled={busy} onclick={() => (removingCreds = r.host)}
									>{t('registryji.ukloniVjerodajnice')}</button
								>
							{/if}
							<button type="button" class="link" disabled={busy} onclick={() => (removing = r.host)}>{t('registryji.obrisi')}</button>
						</td>
					</tr>
				{/each}
			</tbody>
		</table>
	{:else}
		<p class="mu">{t('registryji.prazno')}</p>
	{/if}
{/if}

{#if editing === null}
	<div class="top">
		<Btn variant="dark" disabled={busy} onclick={() => open(null)}>{t('registryji.dodaj')}</Btn>
	</div>
{:else}
	<form
		class="add"
		autocomplete="off"
		onsubmit={(e) => {
			e.preventDefault();
			save();
		}}
	>
		<div class="field">
			<label for="reg-host">{t('registryji.host')}</label>
			<input
				id="reg-host"
				type="text"
				spellcheck="false"
				placeholder={t('registryji.hostPrimjer')}
				disabled={editing !== ''}
				bind:value={host}
			/>
		</div>
		{#if !insecure}
			<div class="field">
				<label for="reg-user">{t('registryji.korisnik')}</label>
				<input id="reg-user" type="text" spellcheck="false" autocomplete="off" bind:value={username} />
			</div>
			<div class="field">
				<label for="reg-pass">{t('registryji.lozinka')}</label>
				<input
					id="reg-pass"
					type="password"
					autocomplete="new-password"
					placeholder={storedCreds ? t('registryji.lozinkaZadrzi') : t('registryji.lozinkaNova')}
					bind:value={password}
				/>
			</div>
		{/if}
		<label class="chk"><input type="checkbox" bind:checked={insecure} /> {t('registryji.insecure')}</label>
		{#if insecure}<div class="note msg" role="note">{t('registryji.insecureUpozorenje')}</div>{/if}
		{#if blockedByCreds}<div class="note bad msg" role="alert">{t('registryji.insecureImaVjerodajnice')}</div>{/if}
		<div class="btns">
			<Btn variant="dark" type="submit" disabled={busy || blockedByCreds || !(editing || host.trim())}
				>{t('registryji.spremi')}</Btn
			>
			<Btn onclick={close}>{t('registryji.odustani')}</Btn>
		</div>
	</form>
{/if}

<Confirm
	open={removing !== null}
	message={t('registryji.obrisiPotvrda', { host: removing ?? '' })}
	confirmLabel={t('registryji.obrisiPotvrdi')}
	onconfirm={remove}
	oncancel={() => (removing = null)}
/>

<Confirm
	open={removingCreds !== null}
	message={t('registryji.ukloniVjerodajnicePotvrda', { host: removingCreds ?? '' })}
	confirmLabel={t('registryji.ukloniVjerodajnicePotvrdi')}
	onconfirm={removeCreds}
	oncancel={() => (removingCreds = null)}
/>

<style>
	.intro {
		font-size: 12.5px;
		margin-bottom: 14px;
	}

	.top {
		margin-top: 14px;
	}

	.msg {
		margin: 10px 0;
	}

	td :global(.chip) {
		margin-inline-start: 8px;
	}

	.act {
		text-align: end;
		white-space: nowrap;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
		margin-inline-start: 12px;
	}

	.add {
		margin-top: 20px;
		border-top: 1px dashed var(--soft);
		padding-top: 16px;
		max-width: 640px;
	}

	.chk {
		display: flex;
		gap: 8px;
		align-items: center;
		font-size: 13px;
		margin: 6px 0;
	}

	.chk input {
		width: auto;
	}

	.btns {
		display: flex;
		gap: 10px;
		margin-top: 12px;
	}
</style>
