<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { api, ApiError, ThrottledError, type LoginStep } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { isLang, language, LANGUAGES, TRANSLATIONS_GUIDE } from '#lib/i18n/languages.ts';
	import { initLang, locale, setLang } from '#lib/i18n/locale.svelte.ts';
	import { qrPath } from '#lib/qr.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/**
	 * Prijava u koracima (mockup `vLogin`): korisnik i lozinka, zatim kod TOTP-a ili prvi upis TOTP-a (QR iz `uri`,
	 * tajna kao tekst i prvi kod). Karta iz prvog koraka vrijedi 5 min; nakon isteka prijava kreće ispočetka.
	 */
	let username = $state('');
	let password = $state('');
	let code = $state('');
	let step = $state<LoginStep | null>(null);
	let busy = $state(false);
	let error = $state<string | null>(null);

	const qr = $derived(step?.step === 'enroll' ? qrPath(step.uri) : null);

	// prije prijave: zadnji izbor u pregledniku, jezik preglednika ili zadani jezik klastera (GET /api/public)
	// kontroler u načinu postavljanja (nema repoa ni korisnika): čarobnjak umjesto prijave
	onMount(() => {
		const info = api.publicInfo();
		void info.then((p) => (p.setupRequired ? goto('/setup') : undefined)).catch(() => {});
		void initLang(null, async () => (await info).defaultLanguage).catch(() => {});
	});

	/** Izbor na prijavi vrijedi u ovom pregledniku; nakon prijave prednost ima jezik spremljen uz korisnika. */
	function chooseLang(e: Event) {
		const v = (e.currentTarget as HTMLSelectElement).value;
		if (isLang(v)) void setLang(v);
	}

	function message(err: unknown): string {
		if (err instanceof ThrottledError) {
			return err.retryAfter
				? t('prijava.previse', { min: Math.max(1, Math.ceil(err.retryAfter / 60)) })
				: t('prijava.previseKasnije');
		}
		if (err instanceof ApiError) {
			// 401 i 503 (LDAP ne radi) nose poruku kontrolera
			if (err.status === 401) return err.message || t('greska.prijava');
			if (err.status === 503) return err.message;
			return t('greska.opcenito', { poruka: err.message });
		}
		return t('greska.mreza');
	}

	async function run(call: () => Promise<LoginStep | null>) {
		busy = true;
		error = null;
		try {
			const next = await call();
			if (next) {
				step = next;
				code = '';
				password = '';
			} else {
				session.me = null;
				await goto('/');
			}
		} catch (err) {
			error = message(err);
		} finally {
			busy = false;
		}
	}

	function submit(e: SubmitEvent) {
		e.preventDefault();
		const s = step;
		if (!s) run(() => api.login(username, password));
		else if (s.step === 'totp') run(() => api.loginTotp(s.ticket, code.trim()));
		else run(() => api.loginEnroll(s.ticket, code.trim()));
	}

	function restart() {
		step = null;
		code = '';
		error = null;
	}
</script>

<div class="login">
	<div class="logo">spaas<i>/</i></div>
	<form onsubmit={submit}>
		<Panel legend={step?.step === 'enroll' ? t('prijava.upisNaslov') : t('prijava.legenda')}>
			<div class="field">
				<label for="ll">{t('jezik.oznaka')}</label>
				<select id="ll" value={locale.lang} onchange={chooseLang}>
					{#each LANGUAGES as l (l.code)}
						<option value={l.code} lang={l.code}>{l.name}{l.beta ? ` (${t('jezik.beta')})` : ''}</option>
					{/each}
				</select>
				{#if language(locale.lang).beta}
					<small class="beta"
						><span title={t('jezik.betaOpis')}><Chip variant="ghost">{t('jezik.beta')}</Chip></span>
						<a href={TRANSLATIONS_GUIDE} target="_blank" rel="noopener noreferrer">{t('jezik.strojni')}</a></small
					>
				{/if}
			</div>
			{#if !step}
				<div class="field">
					<label for="lu">{t('prijava.korisnik')}</label>
					<input id="lu" type="text" autocomplete="username" bind:value={username} required />
				</div>
				<div class="field">
					<label for="lp">{t('prijava.lozinka')}</label>
					<input id="lp" type="password" autocomplete="current-password" bind:value={password} required />
				</div>
			{:else if step.step === 'totp'}
				<p class="mu small desc">{t('prijava.totpOpis')}</p>
				<div class="field">
					<label for="lt">{t('prijava.totp')}</label>
					<!-- svelte-ignore a11y_autofocus -->
					<input
						id="lt"
						type="text"
						inputmode="numeric"
						autocomplete="one-time-code"
						pattern={'[0-9]{6}'}
						maxlength="6"
						placeholder={t('prijava.totpPlaceholder')}
						autofocus
						bind:value={code}
						required
					/>
				</div>
			{:else}
				<p class="mu small desc">{t('prijava.upisOpis')}</p>
				{#if qr}
					<div class="qr" role="img" aria-label={t('prijava.upisQr')}>
						<svg viewBox="0 0 {qr.size} {qr.size}" shape-rendering="crispEdges" aria-hidden="true">
							<rect width={qr.size} height={qr.size} fill="#fff" />
							<path d={qr.path} fill="#000" />
						</svg>
					</div>
				{/if}
				<div class="field">
					<span class="flabel">{t('prijava.upisTajna')}</span>
					<code class="secret">{step.secret}</code>
				</div>
				<div class="field">
					<label for="le">{t('prijava.prviKod')}</label>
					<input
						id="le"
						type="text"
						inputmode="numeric"
						autocomplete="one-time-code"
						pattern={'[0-9]{6}'}
						maxlength="6"
						placeholder={t('prijava.totpPlaceholder')}
						bind:value={code}
						required
					/>
				</div>
			{/if}
			{#if error}
				<p class="err" role="alert">{error}</p>
			{/if}
			<div class="btns row">
				{#if step}
					<button type="button" class="link small" onclick={restart}>{t('prijava.ispocetka')}</button>
				{:else}
					<span class="mu small">{t('prijava.lokalni')}</span>
				{/if}
				<Btn variant="primary" type="submit" disabled={busy}
					>{busy
						? t('prijava.uTijeku')
						: !step
							? t('prijava.gumb')
							: step.step === 'totp'
								? t('prijava.potvrdi')
								: t('prijava.upisGumb')}</Btn
				>
			</div>
			{#snippet foot()}<span>{t('prijava.podnozje')}</span>{/snippet}
		</Panel>
	</form>
</div>

<style>
	.beta {
		display: flex;
		gap: 6px;
		align-items: center;
		margin-block-start: 4px;
		font-size: 11px;
	}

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

	.desc {
		margin-bottom: 12px;
	}

	.qr {
		width: 180px;
		margin: 0 auto 14px;
	}

	.qr svg {
		display: block;
		width: 100%;
		height: auto;
	}

	.secret {
		word-break: break-all;
		user-select: all;
	}

	.link {
		background: none;
		border: 0;
		padding: 0;
		color: var(--mu);
		cursor: pointer;
		text-decoration: underline dotted;
		text-underline-offset: 3px;
	}
</style>
