<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { api, ApiError, describe, type SetupDone, type SetupInfo } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { LANGUAGES, isLang } from '#lib/i18n/languages.ts';
	import { locale, setLang } from '#lib/i18n/locale.svelte.ts';
	import { copyText } from '#lib/nodes/nodes.ts';
	import {
		MIN_PASSWORD,
		adminStepReady,
		canFinish,
		dnsStepReady,
		domainStepReady,
		gitReady,
		setupRequest,
		tokenFromFragment,
		waitForRestart,
		type SetupForm
	} from '#lib/setup.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/**
	 * Čarobnjak postavljanja (način postavljanja kontrolera, samo kroz SSH tunel). Koraci: domena i TLS, DNS, git (otisak
	 * s potvrdom, deploy ključ), administrator i jezik, pregled. Nakon slanja čeka restart kontrolera i vodi na prijavu.
	 */
	const TOKEN_KEY = 'spaas-setup-token';
	/** lokalni račun koji čarobnjak stvara (`SetupService.ADMIN`) */
	const ADMIN_USER = 'admin';
	const STEPS = ['postavljanje.k1', 'postavljanje.k2', 'postavljanje.k3', 'postavljanje.k4', 'postavljanje.k5'];

	let token = $state<string | null>(null);
	let info = $state<SetupInfo | null>(null);
	let loadError = $state<string | null>(null);
	let finished = $state(false);
	let step = $state(0);
	let busy = $state(false);
	let error = $state<string | null>(null);
	let copied = $state(false);
	let done = $state<SetupDone | null>(null);
	let restartFailed = $state(false);

	let form = $state<SetupForm>({
		baseDomain: '',
		acmeEmail: '',
		tls: 'dns',
		dnsProvider: '',
		dnsValues: {},
		git: { repo: '', probe: null, confirmed: false },
		adminPassword: '',
		adminPassword2: '',
		language: locale.lang,
		publicAddress: ''
	});

	const provider = $derived(info?.dnsProviders.find((p) => p.id === form.dnsProvider) ?? null);
	const stepReady = $derived(
		[domainStepReady(form), dnsStepReady(form), gitReady(form.git), adminStepReady(form), canFinish(form)][step]
	);

	onMount(() => {
		// token iz fragmenta ide u sessionStorage (osvježavanje stranice) i odmah nestaje iz adresne trake
		const fromHash = tokenFromFragment(location.hash);
		if (fromHash) {
			try {
				sessionStorage.setItem(TOKEN_KEY, fromHash);
			} catch {
				// bez spremišta token vrijedi do osvježavanja
			}
			history.replaceState(history.state, '', location.pathname);
		}
		let stored: string | null = null;
		try {
			stored = sessionStorage.getItem(TOKEN_KEY);
		} catch {
			stored = null;
		}
		token = fromHash ?? stored;
		if (token) void load();
	});

	async function load() {
		if (!token) return;
		loadError = null;
		try {
			info = await api.setupInfo(token);
			if (!form.dnsProvider) chooseProvider(info.dnsProviders[0]?.id ?? '');
			if (!form.publicAddress && info.publicAddress) form.publicAddress = info.publicAddress;
		} catch (e) {
			if (e instanceof ApiError && e.status === 404) finished = true;
			else loadError = describe(e);
		}
	}

	function chooseProvider(id: string) {
		form.dnsProvider = id;
		const keys = info?.dnsProviders.find((p) => p.id === id)?.envKeys ?? [];
		form.dnsValues = Object.fromEntries(keys.map((k) => [k, form.dnsValues[k] ?? '']));
	}

	function chooseLang(e: Event) {
		const v = (e.currentTarget as HTMLSelectElement).value;
		form.language = v;
		if (isLang(v)) void setLang(v);
	}

	/** Prvi klik: host ključ i otisak; nakon potvrde otiska: pristup deploy ključem s tim ključem. */
	async function probe() {
		if (!token) return;
		busy = true;
		error = null;
		const repo = form.git.repo.trim();
		const known = form.git.probe && form.git.probe.repo === repo ? form.git.probe : null;
		try {
			const hostKey = known?.hostKey && form.git.confirmed ? known.hostKey : null;
			const p = await api.setupProbe(token, repo, hostKey);
			form.git = { repo: form.git.repo, probe: { ...p, repo }, confirmed: hostKey !== null && form.git.confirmed };
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function copyKey() {
		if (info) copied = await copyText(info.sshPublicKey);
	}

	async function finish() {
		if (!token || !canFinish(form)) return;
		busy = true;
		error = null;
		try {
			// proces koji obavlja postavljanje; na prijavu tek kad odgovori novi (nakon restarta)
			const before = (await api.publicInfo()).bootId;
			done = await api.setup(token, setupRequest(form));
			try {
				sessionStorage.removeItem(TOKEN_KEY);
			} catch {
				// ništa
			}
			if (await waitForRestart(before, api.publicInfo)) await goto('/login');
			else restartFailed = true;
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

<div class="setup">
	<div class="logo">spaas<i>/</i></div>
	<Panel legend={t('postavljanje.naslov')} sub={info ? t('postavljanje.korak', { n: step + 1, ukupno: STEPS.length }) : ''}>
		{#if !token}
			<p class="note bad" role="alert">{t('postavljanje.bezTokena')}</p>
		{:else if finished}
			<p class="note info" role="status">{t('postavljanje.gotovo')}</p>
			<div class="btns"><Btn variant="primary" onclick={() => goto('/login')}>{t('postavljanje.naPrijavu')}</Btn></div>
		{:else if loadError}
			<p class="note bad" role="alert">{loadError}</p>
			<div class="btns"><Btn onclick={load}>{t('greska.ponovi')}</Btn></div>
		{:else if !info}
			<p class="mu">{t('postavljanje.ucitavam')}</p>
		{:else if done}
			{#if done.caddy === 'started'}
				<p class="note info" role="status">{t('postavljanje.caddyPokrenut')}</p>
			{:else if done.caddy === 'skipped'}
				<p class="note" role="note">{t('postavljanje.caddyPreskocen')}</p>
			{:else}
				<p class="note bad" role="alert">{t('postavljanje.caddyNeuspio', { poruka: done.caddyError ?? '' })}</p>
			{/if}
			{#if restartFailed}
				<p class="note bad" role="alert">{t('postavljanje.neVraca')}</p>
			{:else}
				<p class="mu" role="status">{t('postavljanje.cekam')}</p>
			{/if}
		{:else}
			<p class="mu small intro">{t('postavljanje.uvod')}</p>
			<ol class="steps">
				{#each STEPS as s, i (s)}
					<li class:on={i === step} aria-current={i === step ? 'step' : undefined}>{t(s)}</li>
				{/each}
			</ol>

			{#if step === 0}
				<div class="field">
					<label for="su-base">{t('klaster.baznaDomena')}<small>{t('klaster.baznaDomenaPod')}</small></label>
					<input id="su-base" type="text" spellcheck="false" bind:value={form.baseDomain} />
				</div>
				<div class="field">
					<label for="su-email">{t('klaster.acmeEmail')}<small>{t('klaster.acmeEmailPod')}</small></label>
					<input id="su-email" type="email" spellcheck="false" bind:value={form.acmeEmail} />
				</div>
				<div class="field">
					<label for="su-public">{t('postavljanje.javnaAdresa')}<small>{t('postavljanje.javnaAdresaPod')}</small></label>
					<input id="su-public" type="text" spellcheck="false" bind:value={form.publicAddress} />
				</div>
				<div class="field">
					<span class="flabel">{t('postavljanje.tls')}</span>
					<div class="radio" role="radiogroup" aria-label={t('postavljanje.tls')}>
						<label><input type="radio" name="su-tls" value="dns" bind:group={form.tls} />{t('postavljanje.tlsDns')}</label>
						<label><input type="radio" name="su-tls" value="internal" bind:group={form.tls} />{t('postavljanje.tlsInterni')}</label>
					</div>
				</div>
			{:else if step === 1}
				{#if form.tls === 'internal'}
					<p class="note" role="note">{t('postavljanje.dnsInterni')}</p>
				{:else}
					<div class="field">
						<span class="flabel">{t('klaster.dnsProvider')}</span>
						<div class="radio" role="radiogroup" aria-label={t('klaster.dnsProvider')}>
							{#each info.dnsProviders as p (p.id)}
								<label
									><input
										type="radio"
										name="su-dns"
										value={p.id}
										checked={form.dnsProvider === p.id}
										onchange={() => chooseProvider(p.id)}
									/>{p.id}</label
								>
							{/each}
						</div>
					</div>
					{#each provider?.envKeys ?? [] as k (k)}
						<div class="field">
							<label for="su-dns-{k}"><code>{k}</code></label>
							<input id="su-dns-{k}" type="password" autocomplete="off" spellcheck="false" bind:value={form.dnsValues[k]} />
						</div>
					{/each}
					<p class="mu small">{t('postavljanje.dnsOpis')}</p>
				{/if}
			{:else if step === 2}
				<div class="field">
					<span class="flabel">{t('klaster.gitDeployKey')}</span>
					<div class="hk">
						<code class="key" data-testid="setup-deploy-key">{info.sshPublicKey}</code>
						<p class="mu small">{t('postavljanje.deployKeyOpis')}</p>
						<div>
							<button type="button" class="link" onclick={copyKey}>{copied ? t('webhook.kopirano') : t('webhook.kopiraj')}</button>
						</div>
					</div>
				</div>
				<div class="field">
					<label for="su-repo">{t('postavljanje.repo')}<small>{t('postavljanje.repoPod')}</small></label>
					<input id="su-repo" type="text" spellcheck="false" placeholder={t('postavljanje.repoPrimjer')} bind:value={form.git.repo} />
				</div>
				{#if form.git.probe && form.git.probe.repo === form.git.repo.trim()}
					{#if form.git.probe.fingerprint}
						<div class="field">
							<span class="flabel">{t('klaster.gitOtisak')}</span>
							<div class="hk">
								<code class="fp" data-testid="setup-fingerprint">{form.git.probe.fingerprint}</code>
								<p class="mu small">{t('postavljanje.otisakOpis')}</p>
								<label class="check">
									<input type="checkbox" bind:checked={form.git.confirmed} />
									<span>{t('klaster.gitOtisakPotvrdi')}</span>
								</label>
							</div>
						</div>
					{/if}
					{#if form.git.probe.reachable === true}
						<p class="note info" role="status">{t('postavljanje.pristupOk')}</p>
					{:else if form.git.probe.authFailed}
						<p class="note bad" role="alert">{t('postavljanje.pristupOdbijen')}</p>
					{:else if form.git.probe.reachable === false}
						<p class="note bad" role="alert">{t('postavljanje.nedostupan', { poruka: form.git.probe.error ?? '' })}</p>
					{/if}
				{/if}
				<div class="btns">
					<Btn disabled={busy || form.git.repo.trim() === ''} onclick={probe}
						>{form.git.probe?.hostKey && form.git.confirmed && form.git.probe.repo === form.git.repo.trim()
							? t('postavljanje.provjeri')
							: t('postavljanje.dohvatiOtisak')}</Btn
					>
				</div>
			{:else if step === 3}
				<div class="field">
					<span class="flabel">{t('prijava.korisnik')}</span>
					<code>{ADMIN_USER}</code>
				</div>
				<div class="field">
					<label for="su-pw">{t('postavljanje.lozinka')}<small>{t('postavljanje.lozinkaPod', { n: MIN_PASSWORD })}</small></label>
					<input id="su-pw" type="password" autocomplete="new-password" bind:value={form.adminPassword} />
				</div>
				<div class="field">
					<label for="su-pw2">{t('postavljanje.lozinka2')}</label>
					<input id="su-pw2" type="password" autocomplete="new-password" bind:value={form.adminPassword2} />
				</div>
				{#if form.adminPassword2 !== '' && form.adminPassword !== form.adminPassword2}
					<p class="note bad" role="alert">{t('postavljanje.lozinkeRazlicite')}</p>
				{/if}
				<div class="field">
					<label for="su-lang">{t('klaster.zadaniJezik')}<small>{t('klaster.zadaniJezikPod')}</small></label>
					<select id="su-lang" value={form.language} onchange={chooseLang}>
						{#each LANGUAGES as l (l.code)}
							<option value={l.code} lang={l.code}>{l.name}{l.beta ? ` (${t('jezik.beta')})` : ''}</option>
						{/each}
					</select>
				</div>
			{:else}
				<dl class="review">
					<dt>{t('klaster.baznaDomena')}</dt>
					<dd>{form.baseDomain.trim().toLowerCase()}</dd>
					<dt>{t('postavljanje.tls')}</dt>
					<dd>{form.tls === 'dns' ? `${t('postavljanje.tlsDns')} · ${form.dnsProvider}` : t('postavljanje.tlsInterni')}</dd>
					<dt>{t('postavljanje.repo')}</dt>
					<dd><code>{form.git.repo.trim()}</code></dd>
					<dt>{t('postavljanje.putanja')}</dt>
					<dd><code>{info.basePath}</code></dd>
					<dt>{t('postavljanje.edge')}</dt>
					<dd><code>{info.edgeAddress}</code></dd>
					<dt>{t('postavljanje.javnaAdresa')}</dt>
					<dd><code>{form.publicAddress.trim()}</code></dd>
				</dl>
				<p class="mu small">{t('postavljanje.pregledOpis')}</p>
			{/if}

			{#if error}<p class="note bad" role="alert">{error}</p>{/if}
			<div class="btns row">
				<Btn disabled={busy || step === 0} onclick={() => (step -= 1)}>{t('postavljanje.natrag')}</Btn>
				{#if step < STEPS.length - 1}
					<Btn variant="dark" disabled={busy || !stepReady} onclick={() => (step += 1)}>{t('postavljanje.dalje')}</Btn>
				{:else}
					<Btn variant="primary" disabled={busy || !canFinish(form)} onclick={finish}
						>{busy ? t('postavljanje.postavljam') : t('postavljanje.postavi')}</Btn
					>
				{/if}
			</div>
		{/if}
		{#snippet foot()}<span>{t('postavljanje.podnozje')}</span>{/snippet}
	</Panel>
</div>

<style>
	.setup {
		max-width: 640px;
		margin: 6vh auto 40px;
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
		grid-template-columns: 150px 1fr;
	}

	.intro {
		margin: 0 0 12px;
	}

	.small {
		font-size: 12.5px;
	}

	.steps {
		display: flex;
		flex-wrap: wrap;
		gap: 6px 14px;
		margin: 0 0 18px;
		padding: 0;
		list-style: none;
		font-size: 12px;
		color: var(--mu);
	}

	.steps li.on {
		color: var(--ink);
		font-weight: 700;
	}

	.hk {
		display: grid;
		gap: 8px;
	}

	.hk .small {
		margin: 0;
	}

	.key,
	.fp {
		font-size: 12px;
		word-break: break-all;
		padding: 6px 8px;
		border: 2px solid var(--ink);
		background: #fff;
	}

	.fp {
		font-weight: 700;
	}

	.check {
		display: flex;
		gap: 8px;
		align-items: center;
	}

	.row {
		margin: 16px 0 4px;
		justify-content: space-between;
	}

	.review {
		display: grid;
		grid-template-columns: 150px 1fr;
		gap: 6px 12px;
		margin: 0 0 12px;
	}

	.review dt {
		font-weight: 500;
	}

	.review dd {
		margin: 0;
		word-break: break-all;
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
