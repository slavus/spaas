<script lang="ts">
	import { onMount } from 'svelte';
	import { describe, type SshKeyChange, type SshKeyView } from '../api';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import { portal } from '../ui/portal';
	import { focusTrap } from '../ui/focusTrap';

	/**
	 * SSH ključ korisnika za nodeove (moj ključ iz izbornika korisnika ili ključ korisnika u Postavke → Korisnici).
	 * Javni ključ je u gitu; na nodeove (blok spaas u authorized_keys roota) ide samo uz `node.manage` na cijelom
	 * klasteru, a uklanja se kad se to pravo izgubi.
	 */
	interface Props {
		title: string;
		load: () => Promise<SshKeyView>;
		save: (key: string) => Promise<SshKeyChange>;
		remove: () => Promise<SshKeyChange>;
		/** „prikaži kao“: samo pregled */
		readonly?: boolean;
		/** prijavljeni korisnik: „postavio X“ samo kad je ključ postavio netko drugi */
		self?: string;
		onclose: () => void;
	}

	let { title, load, save, remove, readonly = false, self, onclose }: Props = $props();

	let current = $state<SshKeyView | null>(null);
	let key = $state('');
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);
	let confirmRemove = $state(false);

	async function refresh() {
		try {
			current = await load();
		} catch (e) {
			error = describe(e);
		}
	}

	onMount(() => {
		void refresh();
	});

	function done(c: SshKeyChange | null, text: string) {
		message = c?.jobId ? `${text} ${t('sshKljuc.raspored')}` : `${text} ${t('sshKljuc.bezRasporeda')}`;
	}

	async function submit() {
		error = null;
		message = null;
		if (!key.trim()) {
			error = t('sshKljuc.obavezan');
			return;
		}
		busy = true;
		try {
			done(await save(key.trim()), t('sshKljuc.spremljen'));
			key = '';
			await refresh();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function doRemove() {
		confirmRemove = false;
		error = null;
		message = null;
		busy = true;
		try {
			done(await remove(), t('sshKljuc.uklonjen'));
			await refresh();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && !confirmRemove) onclose();
	}
</script>

<svelte:window {onkeydown} />

<div class="scrim" use:portal>
	<div class="sh wrap">
		<div class="box" role="dialog" aria-modal="true" aria-labelledby="ssh-title" use:focusTrap>
			<div class="hd">
				<h2 id="ssh-title">{title}</h2>
				<button type="button" class="x" aria-label={t('potvrda.odustani')} onclick={onclose}>×</button>
			</div>
			<p class="mu small">{t('sshKljuc.opis')}</p>
			{#if current?.ldapSyncOff}
				<div class="note msg" role="note">{t('sshKljuc.ldapBezSinkronizacije')}</div>
			{/if}
			<div class="field">
				<span class="lbl">{t('sshKljuc.trenutni')}</span>
				{#if current === null && !error}
					<div class="mu small">{t('sshKljuc.ucitavam')}</div>
				{:else if current?.key}
					<code class="fp">{current.fingerprint}</code>
					{#if current.setBy && current.setBy !== self}
						<div class="mu small">{t('sshKljuc.postavio', { ime: current.setBy })}</div>
					{/if}
				{:else}
					<div class="mu small">{t('sshKljuc.nema')}</div>
				{/if}
			</div>
			{#if !readonly}
				<form
					autocomplete="off"
					onsubmit={(e) => {
						e.preventDefault();
						submit();
					}}
				>
					<div class="field">
						<label for="ssh-key">{current?.key ? t('sshKljuc.zamijeni') : t('sshKljuc.novi')}</label>
						<textarea id="ssh-key" data-autofocus rows="3" spellcheck="false" placeholder={t('sshKljuc.placeholder')} bind:value={key}
						></textarea>
					</div>
					{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
					{#if message}<div class="note msg" role="status">{message}</div>{/if}
					<div class="btns">
						<Btn variant="primary" type="submit" disabled={busy}>{t('sshKljuc.spremi')}</Btn>
						<Btn onclick={onclose}>{t('sshKljuc.zatvori')}</Btn>
						{#if current?.key}
							<span class="sp"></span>
							<Btn variant="danger" disabled={busy} onclick={() => (confirmRemove = true)}>{t('sshKljuc.ukloni')}</Btn>
						{/if}
					</div>
				</form>
			{:else}
				{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
				<p class="mu small">{t('sshKljuc.samoCitanje')}</p>
				<div class="btns"><Btn onclick={onclose}>{t('sshKljuc.zatvori')}</Btn></div>
			{/if}
		</div>
	</div>
</div>

<Confirm
	open={confirmRemove}
	message={t('sshKljuc.ukloniPotvrda')}
	confirmLabel={t('sshKljuc.ukloni')}
	onconfirm={doRemove}
	oncancel={() => (confirmRemove = false)}
/>

<style>
	.scrim {
		position: fixed;
		inset: 0;
		z-index: 45;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
		overflow: auto;
	}

	.wrap {
		max-width: 620px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
		max-height: calc(100vh - 40px);
		overflow: auto;
	}

	.hd {
		display: flex;
		justify-content: space-between;
		align-items: baseline;
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	h2 {
		font: 600 26px/1.1 var(--cond);
	}

	.x {
		background: none;
		border: 0;
		font-size: 22px;
		line-height: 1;
		cursor: pointer;
		color: var(--mu);
	}

	.lbl {
		font-size: 13px;
	}

	.small {
		font-size: 12.5px;
	}

	.fp {
		font-size: 12.5px;
		word-break: break-all;
	}

	textarea {
		width: 100%;
		font-family: var(--mono, monospace);
		font-size: 12.5px;
	}

	.msg {
		margin: 12px 0 0;
	}

	.btns {
		display: flex;
		gap: 10px;
		margin-top: 18px;
		align-items: center;
	}

	.sp {
		flex: 1;
	}
</style>
