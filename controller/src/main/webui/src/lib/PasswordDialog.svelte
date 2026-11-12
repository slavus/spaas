<script lang="ts">
	import { api, describe } from './api';
	import { t } from './i18n/t';
	import Btn from './ui/Btn.svelte';
	import { focusTrap } from './ui/focusTrap';
	import { portal } from './ui/portal';

	/**
	 * Promjena vlastite lozinke lokalnog računa (i breakglassa): stara i nova lozinka (najmanje 12 znakova, ponovljena).
	 * Kontroler opoziva ostale sesije korisnika. Lozinke ne ostaju u stanju obrasca ni nakon neuspjeha.
	 */
	interface Props {
		onclose: () => void;
	}

	let { onclose }: Props = $props();

	const MIN_PASSWORD = 12;
	let oldPassword = $state('');
	let newPassword = $state('');
	let repeat = $state('');
	let error = $state<string | null>(null);
	let done = $state(false);
	let busy = $state(false);

	async function submit() {
		error = null;
		if (newPassword.length < MIN_PASSWORD) {
			error = t('lozinka.prekratka', { n: MIN_PASSWORD });
		} else if (newPassword !== repeat) {
			error = t('lozinka.neJednake');
		}
		if (error) {
			newPassword = '';
			repeat = '';
			return;
		}
		busy = true;
		try {
			await api.changePassword(oldPassword, newPassword);
			done = true;
		} catch (e) {
			error = describe(e);
		} finally {
			oldPassword = '';
			newPassword = '';
			repeat = '';
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (e.key === 'Escape') onclose();
	}
</script>

<svelte:window {onkeydown} />

<div class="scrim" use:portal>
	<div class="sh wrap">
		<div class="box" role="dialog" aria-modal="true" aria-labelledby="pw-title" use:focusTrap>
			<div class="hd">
				<h2 id="pw-title">{t('lozinka.naslov')}</h2>
				<button type="button" class="x" aria-label={t('potvrda.odustani')} onclick={onclose}>×</button>
			</div>
			{#if done}
				<p class="note msg" role="status">{t('lozinka.promijenjena')}</p>
				<div class="btns"><Btn onclick={onclose}>{t('lozinka.zatvori')}</Btn></div>
			{:else}
				<form
					autocomplete="off"
					onsubmit={(e) => {
						e.preventDefault();
						submit();
					}}
				>
					<div class="field">
						<label for="pw-old">{t('lozinka.stara')}</label>
						<input id="pw-old" type="password" autocomplete="current-password" data-autofocus bind:value={oldPassword} />
					</div>
					<div class="field">
						<label for="pw-new">{t('lozinka.nova')}</label>
						<input
							id="pw-new"
							type="password"
							autocomplete="new-password"
							placeholder={t('lozinka.najmanje', { n: MIN_PASSWORD })}
							bind:value={newPassword}
						/>
					</div>
					<div class="field">
						<label for="pw-repeat">{t('lozinka.ponovi')}</label>
						<input id="pw-repeat" type="password" autocomplete="new-password" bind:value={repeat} />
					</div>
					<p class="mu small">{t('lozinka.opis')}</p>
					{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
					<div class="btns">
						<Btn variant="primary" type="submit" disabled={busy || !oldPassword || !newPassword}
							>{t('lozinka.spremi')}</Btn
						>
						<Btn onclick={onclose}>{t('potvrda.odustani')}</Btn>
					</div>
				</form>
			{/if}
		</div>
	</div>
</div>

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
		max-width: 460px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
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
	}

	.field {
		display: grid;
		gap: 4px;
		margin-bottom: 10px;
	}

	.btns {
		display: flex;
		gap: 10px;
		margin-top: 12px;
	}

	.msg {
		margin-top: 8px;
	}
</style>
