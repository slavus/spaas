<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, ApiError } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let username = $state('');
	let password = $state('');
	let busy = $state(false);
	let error = $state<string | null>(null);

	async function submit(e: SubmitEvent) {
		e.preventDefault();
		busy = true;
		error = null;
		try {
			await api.login(username, password);
			session.user = null;
			await goto('/');
		} catch (err) {
			error =
				err instanceof ApiError
					? err.status === 401
						? t('greska.prijava')
						: t('greska.opcenito', { poruka: err.message })
					: t('greska.mreza');
		} finally {
			busy = false;
		}
	}
</script>

<div class="login">
	<div class="logo">spaas<i>/</i></div>
	<form onsubmit={submit}>
		<Panel legend={t('prijava.legenda')}>
			<div class="field">
				<label for="lu">{t('prijava.korisnik')}</label>
				<input id="lu" type="text" autocomplete="username" bind:value={username} required />
			</div>
			<div class="field">
				<label for="lp">{t('prijava.lozinka')}</label>
				<input id="lp" type="password" autocomplete="current-password" bind:value={password} required />
			</div>
			{#if error}
				<p class="err" role="alert">{error}</p>
			{/if}
			<div class="btns row">
				<span class="mu small">{t('prijava.lokalni')}</span>
				<Btn variant="primary" type="submit" disabled={busy}
					>{busy ? t('prijava.uTijeku') : t('prijava.gumb')}</Btn
				>
			</div>
			{#snippet foot()}<span>{t('prijava.podnozje')}</span>{/snippet}
		</Panel>
	</form>
</div>

<style>
	.login {
		max-width: 440px;
		margin: 9vh auto 0;
		padding: 0 16px;
	}

	.logo {
		font: 700 40px var(--cond);
		text-align: center;
		margin-bottom: 24px;
	}

	.logo i {
		color: var(--or);
		font-style: normal;
	}

	.field {
		grid-template-columns: 110px 1fr;
	}

	.row {
		margin: 14px 0 4px;
		justify-content: space-between;
	}

	.small {
		font-size: 12px;
	}
</style>
