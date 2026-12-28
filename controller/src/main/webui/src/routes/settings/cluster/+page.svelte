<script lang="ts">
	import { api, describe, type ClusterSettingsSaved, type ClusterSettingsView } from '#lib/api.ts';
	import { codeText } from '#lib/errorInfo.ts';
	import { ago, short } from '#lib/format.ts';
	import { LANGUAGES } from '#lib/i18n/languages.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import { copyText } from '#lib/nodes/nodes.ts';
	import {
		RUNTIMES,
		baseDomainChanged,
		dnsComplete,
		dnsFields,
		dnsNeedsCaddyUpgrade,
		dnsRequest,
		generalDirty,
		generalForm,
		generalRequest,
		gitChangeReady,
		remoteRequest,
		type GeneralForm,
		type GitChange
	} from '#lib/settings/cluster.ts';
	import { viewingAs } from '#lib/access.ts';
	import NetworkSwitch from '#lib/settings/NetworkSwitch.svelte';
	import SpaasUpgrade from '#lib/settings/SpaasUpgrade.svelte';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/** Postavke → Klaster (mockup `setCluster`): opće, DNS, git, runtime i mreža. */
	let view = $state<ClusterSettingsView | null>(null);
	let loadError = $state<string | null>(null);
	/** korisnikov Caddy: certifikate i DNS provider podešava on */
	let externalCaddy = $state(false);

	let form = $state<GeneralForm>({ baseDomain: '', acmeEmail: '', defaultLanguage: 'hr' });
	let generalBusy = $state(false);
	let generalError = $state<string | null>(null);
	let generalSaved = $state<ClusterSettingsSaved | null>(null);

	let provider = $state('hetzner');
	/** upisane vrijednosti; nikad se ne pune s kontrolera */
	let dnsValues = $state<Record<string, string>>({});
	let dnsBusy = $state(false);
	let dnsError = $state<string | null>(null);
	let dnsResult = $state<{ commit: string; jobId: string } | null>(null);

	let gitOpen = $state(false);
	let git = $state<GitChange>({ url: '', probe: null, confirmed: false });
	let gitBusy = $state(false);
	let gitError = $state<string | null>(null);
	let restarting = $state(false);

	$effect(() => {
		load();
	});

	async function load() {
		loadError = null;
		try {
			adopt(await api.clusterSettings());
			// dodatak stranici: njegova greška ne skriva postavke
			externalCaddy = (await api.externalCaddy().catch(() => null))?.enabled === true;
		} catch (e) {
			loadError = describe(e);
		}
	}

	function adopt(v: ClusterSettingsView) {
		view = v;
		form = generalForm(v);
		provider = v.dnsProvider && v.dnsProviders.some((p) => p.id === v.dnsProvider) ? v.dnsProvider : (v.dnsProviders[0]?.id ?? '');
		dnsValues = {};
	}

	// poveznica s odjeljkom (npr. „uredi mrežu“ u podnožju topologije, `#mreza`): odjeljak postoji tek nakon učitavanja
	let anchored = false;
	$effect(() => {
		if (!view || anchored) return;
		anchored = true;
		const id = decodeURIComponent(location.hash.slice(1));
		if (id) queueMicrotask(() => document.getElementById(id)?.scrollIntoView?.());
	});

	const dirty = $derived(view !== null && generalDirty(view, form));
	const domainChange = $derived(view !== null && baseDomainChanged(view, form));
	const fields = $derived(view ? dnsFields(view, provider, dnsValues) : []);
	const needsUpgrade = $derived(view !== null && dnsNeedsCaddyUpgrade(view, provider));
	const dnsReady = $derived(view !== null && dnsComplete(view, provider, dnsValues));

	async function saveGeneral() {
		if (!view) return;
		generalBusy = true;
		generalError = null;
		generalSaved = null;
		try {
			const r = await api.putClusterSettings(generalRequest(view, form));
			adopt(await api.clusterSettings());
			generalSaved = r;
			toast(t('klaster.spremljeno', { commit: short(r.commit) }));
		} catch (e) {
			generalError = describe(e);
		} finally {
			generalBusy = false;
		}
	}

	async function saveDns() {
		if (!view) return;
		dnsBusy = true;
		dnsError = null;
		dnsResult = null;
		try {
			dnsResult = await api.putClusterDns(dnsRequest(view, provider, dnsValues));
			toast(t('klaster.spremljeno', { commit: short(dnsResult.commit) }));
			adopt(await api.clusterSettings());
		} catch (e) {
			dnsError = describe(e);
		} finally {
			dnsBusy = false;
		}
	}

	function openGit() {
		git = { url: '', probe: null, confirmed: false };
		gitError = null;
		gitOpen = true;
	}

	async function probeGit() {
		gitBusy = true;
		gitError = null;
		const url = git.url.trim();
		try {
			const p = await api.probeGitRemote(url);
			git = { url: git.url, probe: { ...p, url }, confirmed: false };
		} catch (e) {
			gitError = describe(e);
		} finally {
			gitBusy = false;
		}
	}

	async function changeGit() {
		if (!view || !gitChangeReady(git)) return;
		gitBusy = true;
		gitError = null;
		try {
			await api.changeGitRemote(remoteRequest(view, git));
			restarting = true;
			gitOpen = false;
		} catch (e) {
			gitError = describe(e);
		} finally {
			gitBusy = false;
		}
	}

	/** ishod kopiranja javlja toast (`copyText`) */
	async function copyKey() {
		if (view?.deployKey) await copyText(view.deployKey);
	}

	function warningText(w: { code: string; message: string; count: number | null }): string {
		const text = codeText(w.code) ?? w.message;
		return w.count === null ? text : `${text} (${w.count})`;
	}
</script>

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
	<div class="btns retry"><Btn onclick={load}>{t('greska.ponovi')}</Btn></div>
{:else if !view}
	<p class="mu">{t('klaster.ucitavam')}</p>
{:else}
	<p class="intro mu">{t('klaster.uvod', { ime: view.name })}</p>
	{#if restarting}
		<div class="note info" role="status">{t('klaster.gitRestart')}</div>
	{/if}
	<div class="g2">
		<div class="stack col">
			<Panel legend={t('klaster.opce')} sub={t('klaster.opcePod')}>
				<div class="field">
					<label for="cl-base">{t('klaster.baznaDomena')}<small>{t('klaster.baznaDomenaPod')}</small></label>
					<input id="cl-base" type="text" spellcheck="false" bind:value={form.baseDomain} />
				</div>
				{#if domainChange}
					<div class="note bad" role="note">{t('klaster.domenaUpozorenje', { domena: view.baseDomain })}</div>
				{/if}
				<div class="field">
					<label for="cl-email">{t('klaster.acmeEmail')}<small>{t('klaster.acmeEmailPod')}</small></label>
					<input id="cl-email" type="email" spellcheck="false" bind:value={form.acmeEmail} />
				</div>
				<div class="field">
					<label for="cl-lang">{t('klaster.zadaniJezik')}<small>{t('klaster.zadaniJezikPod')}</small></label>
					<div>
						<select id="cl-lang" bind:value={form.defaultLanguage}>
							{#each LANGUAGES as l (l.code)}
								<option value={l.code}>{l.name}{l.beta ? ` (${t('jezik.beta')})` : ''}</option>
							{/each}
						</select>
						<p class="small mu">{t('klaster.zadaniJezikOpis')}</p>
					</div>
				</div>
				{#snippet foot()}
					<span>
						{#if generalSaved}{t('klaster.spremljeno', { commit: short(generalSaved.commit) })}{:else}{t('klaster.opceFoot')}{/if}
					</span>
					<Btn variant="dark" disabled={generalBusy || !dirty} onclick={saveGeneral}
						>{generalBusy ? t('servis.spremam') : t('klaster.spremi')}</Btn
					>
				{/snippet}
			</Panel>
			{#if generalSaved}
				{#each generalSaved.warnings as w (w.code)}
					<div class="note bad" role="note">{warningText(w)}</div>
				{/each}
				{#if generalSaved.applyError}
					<div class="note bad" role="alert">{t('klaster.caddyNijePrimijenjen', { poruka: generalSaved.applyError })}</div>
				{/if}
			{/if}
			{#if generalError}<div class="note bad" role="alert">{generalError}</div>{/if}

			{#if externalCaddy}
				<Panel legend={t('klaster.dns')} sub={t('klaster.dnsPod')}>
					<div class="note info" role="note">{t('caddy.vlastitiDns')}</div>
				</Panel>
			{:else}
				<Panel legend={t('klaster.dns')} sub={t('klaster.dnsPod')}>
					{#if view.tlsMode !== 'dns'}
						<div class="note" role="note">{t('klaster.dnsInterni')}</div>
					{/if}
					<div class="field">
						<span class="flabel">{t('klaster.dnsProvider')}</span>
						<div class="radio" role="radiogroup" aria-label={t('klaster.dnsProvider')}>
							{#each view.dnsProviders as p (p.id)}
								<label><input type="radio" name="cl-dns" value={p.id} bind:group={provider} />{p.id}</label>
							{/each}
						</div>
					</div>
					{#each fields as f (f.key)}
						<div class="field">
							<label for="cl-dns-{f.key}"
								><code>{f.key}</code>{#if f.set}<small class="ok-t" data-testid="dns-set-{f.key}">{t('klaster.postavljeno')}</small
									>{:else}<small>{t('klaster.nijePostavljeno')}</small>{/if}</label
							>
							<input
								id="cl-dns-{f.key}"
								type="password"
								autocomplete="off"
								spellcheck="false"
								placeholder={f.set ? t('klaster.dnsZamijeni') : ''}
								value={f.value}
								oninput={(e) => (dnsValues = { ...dnsValues, [f.key]: e.currentTarget.value })}
							/>
						</div>
					{/each}
					{#if view.dnsTokenSet === null}
						<p class="small mu">{t('klaster.dnsEdgeNedostupan')}</p>
					{/if}
					{#if needsUpgrade}
						<div class="note bad" role="note">
							{t('klaster.dnsCaddyStar', { image: view.caddyImage ?? '?' })}
							<a class="u" href="/routes">{t('klaster.dnsCaddyNadogradnja')}</a>
						</div>
					{/if}
					<p class="small mu">{t('klaster.dnsOpis')}</p>
					{#snippet foot()}
						<span
							>{#if dnsResult}{t('klaster.spremljeno', { commit: short(dnsResult.commit) })} ·
								<a class="u" href="/jobs/{dnsResult.jobId}">{t('posao.otvori')}</a>{:else}{t('klaster.dnsFoot')}{/if}</span
						>
						<Btn
							variant="dark"
							disabled={dnsBusy || needsUpgrade || !dnsReady}
							onclick={saveDns}>{dnsBusy ? t('servis.spremam') : t('klaster.dnsSpremi')}</Btn
						>
					{/snippet}
				</Panel>
			{/if}
			{#if dnsError}<div class="note bad" role="alert">{dnsError}</div>{/if}
		</div>

		<div class="stack col">
			<Panel legend={t('klaster.git')} sub={t('klaster.gitPod')}>
				<div class="field">
					<span class="flabel">{t('klaster.gitUrl')}</span>
					<code class="val">{view.git.url ?? '-'}</code>
				</div>
				<div class="field">
					<span class="flabel">{t('klaster.gitHead')}</span>
					<code class="val">{short(view.git.head)}</code>
				</div>
				<div class="field">
					<span class="flabel">{t('klaster.gitSinkronizacija')}</span>
					<span>{view.git.syncedAt ? ago(view.git.syncedAt) : t('klaster.gitNikad')}</span>
				</div>
				{#if view.git.error}
					<div class="note bad" role="alert">{t('klaster.gitGreska', { poruka: view.git.error })}</div>
				{/if}
				{#if gitOpen}
					<div class="gitdlg" role="group" aria-label={t('klaster.gitPromjena')}>
						<div class="field">
							<label for="cl-git-url">{t('klaster.gitNoviUrl')}<small>{t('klaster.gitNoviUrlPod')}</small></label>
							<input
								id="cl-git-url"
								type="text"
								spellcheck="false"
								placeholder={t('klaster.gitPrimjer')}
								bind:value={git.url}
							/>
						</div>
						{#if view.deployKey}
							<div class="field">
								<span class="flabel">{t('klaster.gitDeployKey')}</span>
								<div class="hk">
									<code class="val key">{view.deployKey}</code>
									<p class="small mu">{t('klaster.gitDeployKeyOpis')}</p>
									<div>
										<button type="button" class="link" onclick={copyKey}>{t('webhook.kopiraj')}</button>
									</div>
								</div>
							</div>
						{/if}
						{#if git.probe && git.probe.url === git.url.trim()}
							{#if git.probe.fingerprint}
								<div class="field">
									<span class="flabel">{t('klaster.gitOtisak')}</span>
									<div class="hk">
										<code class="fp" data-testid="git-fingerprint">{git.probe.fingerprint}</code>
										<label class="check">
											<input type="checkbox" bind:checked={git.confirmed} />
											<span>{t('klaster.gitOtisakPotvrdi')}</span>
										</label>
									</div>
								</div>
							{/if}
							{#if !git.probe.reachable}
								<div class="note bad" role="alert">{t('klaster.gitNedostupan', { poruka: git.probe.error ?? '' })}</div>
							{:else if git.probe.empty}
								<div class="note info" role="status">{t('klaster.gitPrazan')}</div>
							{:else if git.probe.containsHead}
								<div class="note info" role="status">{t('klaster.gitSadrzi')}</div>
							{:else if git.probe.behind}
								<div class="note info" role="status">{t('klaster.gitZaostaje')}</div>
							{:else}
								<div class="note bad" role="alert">{t('klaster.gitRazisao')}</div>
							{/if}
						{/if}
						<div class="btns">
							<Btn disabled={gitBusy || git.url.trim() === ''} onclick={probeGit}>{t('klaster.gitProvjeri')}</Btn>
							<Btn variant="dark" disabled={gitBusy || !gitChangeReady(git)} onclick={changeGit}>{t('klaster.gitPromijeni')}</Btn>
							<Btn onclick={() => (gitOpen = false)}>{t('potvrda.odustani')}</Btn>
						</div>
						<p class="small mu">{t('klaster.gitPromjenaOpis')}</p>
						{#if gitError}<div class="note bad" role="alert">{gitError}</div>{/if}
					</div>
				{:else}
					<div class="btns">
						<Btn disabled={restarting} onclick={openGit}>{t('klaster.gitPromjena')}</Btn>
					</div>
				{/if}
			</Panel>

			<Panel legend={t('klaster.runtime')} sub={t('klaster.runtimePod')}>
				<div class="field">
					<span class="flabel">{t('klaster.runtime')}</span>
					<div class="radio" role="radiogroup" aria-label={t('klaster.runtime')}>
						{#each RUNTIMES as r (r.id)}
							<label class:dis={!r.enabled}
								><input type="radio" name="cl-runtime" value={r.id} checked={r.id === view.runtime} disabled={!r.enabled} />{r.label}{#if !r.enabled}
									<small>{t('klaster.kasnije')}</small>{/if}</label
							>
						{/each}
					</div>
				</div>
				<table class="tight">
					<thead><tr><th>{t('klaster.node')}</th><th>{t('klaster.dockerVerzija')}</th></tr></thead>
					<tbody>
						{#each view.nodes as n (n.node)}
							<tr><td>{n.node}</td><td class="mu">{n.dockerVersion ?? '-'}</td></tr>
						{/each}
					</tbody>
				</table>
			</Panel>

			<Panel id="mreza" legend={t('klaster.mreza')} sub={t('klaster.mrezaPod')}>
				<NetworkSwitch clusterName={view.name} readonly={viewingAs(session.me)} onchanged={load} />
			</Panel>

			<Panel legend={t('klaster.verzija')} sub={t('klaster.verzijaPod')}>
				<SpaasUpgrade readonly={viewingAs(session.me)} />
			</Panel>
		</div>
	</div>
{/if}

<style>
	.intro {
		font-size: 12.5px;
		max-width: 900px;
		margin-bottom: 22px;
	}

	.col {
		gap: 26px;
	}

	.flabel {
		font-weight: 500;
	}

	.field {
		grid-template-columns: 150px 1fr;
	}

	.small {
		font-size: 12.5px;
		margin: 6px 0 0;
	}

	.hk {
		display: grid;
		gap: 8px;
	}

	.hk .small {
		margin: 0;
	}

	.val {
		font-size: 12.5px;
		word-break: break-all;
	}

	.key {
		padding: 6px 8px;
		border: 2px solid var(--ink);
		background: #fff;
	}

	.fp {
		font-size: 12px;
		font-weight: 700;
		word-break: break-all;
		padding: 6px 8px;
		border: 2px solid var(--ink);
		background: #fff;
	}

	.gitdlg {
		border-top: 1px dashed var(--soft);
		margin-top: 12px;
		padding-top: 12px;
	}

	.radio label.dis {
		opacity: 0.5;
		cursor: not-allowed;
	}

	.radio small {
		font-size: 11px;
		margin-inline-start: 6px;
	}

	.link {
		background: none;
		border: 0;
		padding: 0;
		text-decoration: underline;
		cursor: pointer;
		font: inherit;
		font-size: 12.5px;
	}

	.retry {
		margin-top: 10px;
	}
</style>
