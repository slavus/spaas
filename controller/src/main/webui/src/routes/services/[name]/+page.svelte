<script lang="ts">
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import {
		api,
		ApiError,
		ConflictError,
		describe,
		type ActionResult,
		type EnvEntry,
		type SaveResponse,
		type ServiceDetail,
		type ServiceSummary
	} from '#lib/api.ts';
	import { rememberedJob, rememberJob } from '#lib/adopt.ts';
	import BackupTab from '#lib/backup/BackupTab.svelte';
	import ConvertWizard from '#lib/ConvertWizard.svelte';
	import ServiceLogs from '#lib/ServiceLogs.svelte';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import { refreshStatus, session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Tabs from '#lib/ui/Tabs.svelte';
	import {
		afterSave,
		envForSave,
		initialDrafts,
		type DraftKind,
		type Drafts
	} from '#lib/serviceDrafts.ts';

	const name = $derived(page.params.name ?? '');

	let detail = $state<ServiceDetail | null>(null);
	let summary = $state<ServiceSummary | null>(null);
	let loadError = $state<string | null>(null);
	let tab = $state('pregled');

	// ?tab=backup (npr. s popisa backupa) otvara tu karticu, i pri navigaciji unutar aplikacije
	$effect(() => {
		const q = page.url.searchParams.get('tab');
		if (q) tab = q;
	});

	let drafts = $state<Drafts>({ compose: '', composeMessage: '', envRows: [], envMessage: '' });

	let busy = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);
	/** nakon 409: učitavanje nove verzije zamjenjuje nacrt, pa se prvo traži potvrda */
	let confirmReload = $state(false);

	/** preuzet servis koji još nije usklađen: compose i .env nisu u spaasu nego u izvornom direktoriju */
	const adoption = $derived(
		detail?.spec.adoption && detail.spec.adoption.state !== 'managed' ? detail.spec.adoption : null
	);

	let actionBusy = $state(false);
	let actionLabel = $state('');
	let actionResult = $state<ActionResult | null>(null);
	let actionError = $state<string | null>(null);
	let confirmStop = $state(false);
	let confirmRestart = $state(false);
	let wizard = $state(false);
	/** posao usklađivanja koji još radi (poznat samo ako je pokrenut iz ove kartice preglednika) */
	let convertJob = $state<string | null>(null);
	let confirmAbort = $state(false);
	let abortError = $state<string | null>(null);

	const dirty = $derived(detail !== null && drafts.compose !== detail.compose);
	const led = { ok: 'ok', drift: 'drift', 'apply-failed': 'err' } as const;

	$effect(() => {
		load(name);
	});

	// nepoznata kartica iz adrese (npr. backup za preuzet servis) vraća se na pregled
	$effect(() => {
		if (detail && !tabs.some((x) => x.id === tab)) tab = 'pregled';
	});

	// ishod spremanja odnosi se na karticu na kojoj je nastao
	$effect(() => {
		void tab;
		result = null;
		saveError = null;
	});

	async function load(n: string) {
		loadError = null;
		try {
			const [d, all] = await Promise.all([api.service(n), api.services()]);
			detail = d;
			summary = all.find((s) => s.name === n) ?? null;
			drafts = initialDrafts(d);
			convertJob = d.spec.adoption?.state === 'converting' ? await runningJob(n) : null;
		} catch (e) {
			detail = null;
			loadError =
				e instanceof ApiError && e.status === 404
					? t('servis.nePostoji', { ime: n })
					: t('greska.opcenito', { poruka: e instanceof Error ? e.message : String(e) });
		}
	}

	/**
	 * Compose kartica šalje svoj nacrt i `env: null` (stari .env); .env kartica šalje compose iz gita i svoje retke.
	 * Uneseni tekst ostaje i kad spremanje ne uspije (409, 422); nakon uspjeha osvježava se samo spremljena kartica.
	 */
	async function save(kind: DraftKind) {
		if (!detail) return;
		const req: { compose: string; env: EnvEntry[] | null; message: string } =
			kind === 'compose'
				? { compose: drafts.compose, env: null, message: drafts.composeMessage }
				: { compose: detail.compose, env: envForSave(drafts.envRows), message: drafts.envMessage };
		busy = true;
		result = null;
		saveError = null;
		try {
			result = await api.save(name, { spec: detail.spec, ...req, apply: true, expectedHead: detail.head });
			const fresh = await api.service(name);
			detail = fresh;
			drafts = afterSave(drafts, fresh, kind);
			await refreshStatus();
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}

	async function runningJob(n: string): Promise<string | null> {
		const id = rememberedJob(n);
		if (!id) return null;
		try {
			return (await api.job(id)).status === 'running' ? id : null;
		} catch {
			return null;
		}
	}

	async function runAction(action: 'restart' | 'stop' | 'start', label: string) {
		actionBusy = true;
		actionLabel = label;
		actionResult = null;
		actionError = null;
		try {
			actionResult = await api.action(name, action);
		} catch (e) {
			actionError = describe(e);
		} finally {
			actionBusy = false;
		}
	}

	async function abortConversion() {
		confirmAbort = false;
		abortError = null;
		try {
			const r = await api.convertAbort(name);
			rememberJob(name, r.jobId);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			abortError = describe(e);
		}
	}

	async function reloadAfterConflict() {
		result = null;
		saveError = null;
		await load(name);
		await refreshStatus();
	}

	/** Plan backupa je spremljen (app.yml, možda i labele u composeu): nacrt composea prati git ako nije mijenjan. */
	async function onBackupSaved(fresh: ServiceDetail) {
		const composeUntouched = detail !== null && drafts.compose === detail.compose;
		detail = fresh;
		if (composeUntouched) drafts = afterSave(drafts, fresh, 'compose');
		try {
			summary = (await api.services()).find((s) => s.name === name) ?? summary;
			await refreshStatus();
		} catch {
			// sažetak i zaglavlje osvježit će se pri sljedećem učitavanju
		}
	}

	function addEnvRow() {
		drafts.envRows.push({ key: '', value: '', secret: false, existing: false });
	}

	function removeEnvRow(i: number) {
		drafts.envRows.splice(i, 1);
	}

	const tabs = $derived(
		adoption
			? [
					{ id: 'pregled', label: t('servis.karticaPregled') },
					{ id: 'izvorne', label: t('preuzet.karticaIzvorne') },
					{ id: 'logovi', label: t('preuzet.karticaLogovi') }
				]
			: [
					{ id: 'pregled', label: t('servis.karticaPregled') },
					{ id: 'compose', label: t('servis.karticaCompose') },
					{ id: 'env', label: t('servis.karticaEnv') },
					{ id: 'backup', label: t('backup.kartica') }
				]
	);
</script>

{#snippet feedback()}
	<SaveFeedback {result} error={saveError} />
	{#if saveError instanceof ConflictError && !saveError.busy}
		<Btn onclick={() => (confirmReload = true)}>{t('servis.ucitajNovo')}</Btn>
	{/if}
{/snippet}

<div class="ph">
	<div>
		<div class="crumb"><a class="u" href="/services">{t('servis.mrvice', { ime: name })}</a></div>
		<h1>
			{#if summary}<Led state={led[summary.state]} />{/if}
			{name}
			{#if adoption?.state === 'unmanaged'}<Chip variant="drift">{t('preuzet.nijeUskladen')}</Chip>{/if}
			{#if adoption?.state === 'converting'}<Chip variant="primary">{t('preuzet.uTijeku')}</Chip>{/if}
		</h1>
	</div>
	{#if detail}
		<div class="meta">
			{#if detail.spec.domain}<b>{detail.spec.domain}</b>, {/if}
			{t('servis.meta', { node: detail.spec.node, n: summary?.containers.length ?? 0 })}
		</div>
	{/if}
</div>

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
{:else if detail}
	<Tabs {tabs} bind:active={tab}>
		{#if adoption}
			{#if tab === 'pregled'}
				<div class="g2">
					<dl class="dl2">
						<dt>{t('servis.node')}</dt>
						<dd>{detail.spec.node}</dd>
						<dt>{t('preuzet.izvorniDir')}</dt>
						<dd><code>{adoption.sourceDir}</code></dd>
						<dt>{t('preuzet.projekt')}</dt>
						<dd>{adoption.project}</dd>
						<dt>{t('preuzet.datoteke')}</dt>
						<dd>{adoption.composeFiles.join(', ')}</dd>
						{#if detail.spec.domain}
							<dt>{t('servis.domena')}</dt>
							<dd>{detail.spec.domain}</dd>
						{/if}
						<dt>{t('servis.commit')}</dt>
						<dd><code>{short(detail.head)}</code></dd>
					</dl>
					<div class="side">
						<p class="mu desc">{t('preuzet.opis')}</p>
						<!-- tijekom usklađivanja akcije bi dirale izvorni projekt dok se podaci kopiraju; i kontroler ih odbija -->
						{#if adoption.state === 'unmanaged'}
							<div class="btns">
								<Btn disabled={actionBusy} onclick={() => (confirmRestart = true)}>{t('preuzet.restart')}</Btn>
								<Btn variant="danger" disabled={actionBusy} onclick={() => (confirmStop = true)}
									>{t('preuzet.zaustavi')}</Btn
								>
								<Btn disabled={actionBusy} onclick={() => runAction('start', t('preuzet.pokreni'))}
									>{t('preuzet.pokreni')}</Btn
								>
								<Btn variant="primary" disabled={wizard} onclick={() => (wizard = true)}>{t('preuzet.uskladi')}</Btn>
							</div>
						{/if}
						{#if actionBusy}
							<p class="mu">{t('preuzet.radim')}</p>
						{:else if actionError}
							<div class="note bad" role="alert">{actionError}</div>
						{:else if actionResult?.ok}
							<div class="note info" role="status">{t('preuzet.akcijaOk', { akcija: actionLabel })}</div>
						{:else if actionResult}
							<div class="note bad" role="alert">
								<b>{t('preuzet.akcijaPala', { akcija: actionLabel })}</b>
								<pre>{actionResult.output}</pre>
							</div>
						{/if}
						{#if adoption.state === 'converting'}
							{#if convertJob}
								<div class="btns"><Btn variant="dark" href="/jobs/{convertJob}">{t('preuzet.pratiPosao')}</Btn></div>
							{:else}
								<div class="note">
									{t('preuzet.vratiOpis')}
									<div class="btns abort">
										<Btn variant="danger" onclick={() => (confirmAbort = true)}>{t('preuzet.vrati')}</Btn>
									</div>
								</div>
								{#if abortError}<div class="note bad" role="alert">{abortError}</div>{/if}
							{/if}
						{/if}
					</div>
				</div>
				{#if wizard && adoption.state === 'unmanaged'}
					<div class="wizard">
						<ConvertWizard
							service={name}
							baseDomain={session.status?.baseDomain ?? ''}
							sources={detail.sources ?? {}}
							oncancel={() => (wizard = false)}
						/>
					</div>
				{/if}
			{:else if tab === 'izvorne'}
				<p class="mu desc">{t('preuzet.izvorneOpis')}</p>
				<div class="stack">
					{#each Object.entries(detail.sources ?? {}) as [file, text] (file)}
						<Code title="{adoption.sourceDir}/{file}" meta={t('preuzet.samoCitanje')} {text} />
					{:else}
						<p class="empty">{t('preuzet.bezIzvornih')}</p>
					{/each}
				</div>
			{:else}
				<ServiceLogs service={name} />
			{/if}
		{:else if tab === 'pregled'}
			<div class="g2">
				<dl class="dl2">
					<dt>{t('servis.node')}</dt>
					<dd>{detail.spec.node}</dd>
					<dt>{t('servis.domena')}</dt>
					<dd>{detail.spec.domain ?? t('servisi.bezDomene')}</dd>
					<dt>{t('servis.izlozen')}</dt>
					<dd>
						{#if detail.spec.expose}{detail.spec.expose.container}:{detail.spec.expose.port}{:else}—{/if}
					</dd>
					<dt>{t('servis.commit')}</dt>
					<dd><code>{short(detail.head)}</code></dd>
				</dl>
				<div>
					<h3 class="s">{t('servis.kontejneri')}</h3>
					<table class="tight">
						<thead>
							<tr>
								<th>{t('servis.kontejneri')}</th>
								<th>{t('servis.slika')}</th>
								<th>{t('servis.backup')}</th>
							</tr>
						</thead>
						<tbody>
							{#each summary?.containers ?? [] as c (c.name)}
								<tr>
									<td>
										<b>{c.name}</b>
										{#if detail.spec.expose?.container === c.name}<Chip variant="dark">{t('servis.izlozen')}</Chip>{/if}
									</td>
									<td>{c.image}</td>
									<td><Chip variant="ghost">{c.backup}</Chip></td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			</div>
		{:else if tab === 'compose'}
			<div class="gm">
				<Code
					title="services/{name}/compose.yml"
					meta={dirty ? t('servis.izmijenjeno') : t('servis.bezIzmjena')}
				>
					<textarea class="ed" spellcheck="false" aria-label="compose.yml" bind:value={drafts.compose}></textarea>
				</Code>
				<div class="side">
					<div class="note info">{t('servis.composeOpis')}</div>
					<label class="lbl" for="cmsg">{t('servis.porukaCommita')}</label>
					<input id="cmsg" type="text" bind:value={drafts.composeMessage} />
					<div class="btns">
						<Btn variant="primary" disabled={busy || !drafts.composeMessage.trim()} onclick={() => save('compose')}
							>{busy ? t('servis.spremam') : t('servis.spremi')}</Btn
						>
					</div>
					{@render feedback()}
				</div>
			</div>
		{:else if tab === 'backup'}
			{#key name}
				<BackupTab service={name} {detail} containers={summary?.containers ?? []} onsaved={onBackupSaved} />
			{/key}
		{:else}
			<div class="gm">
				<div>
					<p class="mu desc">{t('servis.envOpis')}</p>
					{#if drafts.envRows.length === 0}
						<p class="empty">{t('servis.envPrazno')}</p>
					{:else}
						<table class="tight env">
							<thead>
								<tr>
									<th>{t('servis.envKljuc')}</th>
									<th>{t('servis.envVrijednost')}</th>
									<th></th>
								</tr>
							</thead>
							<tbody>
								{#each drafts.envRows as row, i (i)}
									<tr>
										<td>
											{#if row.existing}
												<code>{row.key}</code>
											{:else}
												<input type="text" aria-label={t('servis.envKljuc')} bind:value={row.key} />
											{/if}
											{#if row.secret}<Chip variant="ghost">{t('servis.envTajna')}</Chip>{/if}
										</td>
										<td>
											{#if row.secret && row.existing}
												<input
													type="password"
													autocomplete="new-password"
													placeholder={t('servis.tajnaSkrivena')}
													aria-label={row.key}
													bind:value={row.value}
												/>
											{:else}
												<input type="text" aria-label={row.key || t('servis.envVrijednost')} bind:value={row.value} />
											{/if}
										</td>
										<td><button type="button" class="u rm" onclick={() => removeEnvRow(i)}>{t('servis.envUkloni')}</button></td>
									</tr>
								{/each}
							</tbody>
						</table>
					{/if}
					<div class="btns add"><Btn onclick={addEnvRow}>{t('servis.envDodaj')}</Btn></div>
				</div>
				<div class="side">
					<label class="lbl" for="emsg">{t('servis.porukaCommita')}</label>
					<input id="emsg" type="text" bind:value={drafts.envMessage} />
					<div class="btns">
						<Btn variant="primary" disabled={busy || !drafts.envMessage.trim()} onclick={() => save('env')}
							>{busy ? t('servis.spremam') : t('servis.spremi')}</Btn
						>
					</div>
					{@render feedback()}
				</div>
			</div>
		{/if}
	</Tabs>
{/if}

<Confirm
	open={confirmRestart}
	message={t('preuzet.restartPotvrda', { ime: name })}
	confirmLabel={t('preuzet.restartDa')}
	onconfirm={() => {
		confirmRestart = false;
		runAction('restart', t('preuzet.restart'));
	}}
	oncancel={() => (confirmRestart = false)}
/>

<Confirm
	open={confirmStop}
	message={t('preuzet.zaustaviPotvrda', { ime: name })}
	confirmLabel={t('preuzet.zaustaviDa')}
	onconfirm={() => {
		confirmStop = false;
		runAction('stop', t('preuzet.zaustavi'));
	}}
	oncancel={() => (confirmStop = false)}
/>

<Confirm
	open={confirmAbort}
	message={t('preuzet.vratiPotvrda', { ime: name })}
	confirmLabel={t('preuzet.vratiDa')}
	onconfirm={abortConversion}
	oncancel={() => (confirmAbort = false)}
/>

<Confirm
	open={confirmReload}
	message={t('servis.ucitajNovoPotvrda')}
	confirmLabel={t('servis.ucitajNovoDa')}
	onconfirm={() => {
		confirmReload = false;
		reloadAfterConflict();
	}}
	oncancel={() => (confirmReload = false)}
/>

<style>
	h1 :global(.led) {
		width: 14px;
		height: 14px;
		vertical-align: 6px;
		margin-right: 6px;
	}

	.dl2 {
		display: grid;
		grid-template-columns: 150px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
		align-content: start;
	}

	.dl2 dt {
		color: var(--mu);
	}

	h1 :global(.chip) {
		font: 500 12px var(--mono);
		vertical-align: 8px;
		margin-left: 8px;
	}

	.abort {
		margin-top: 10px;
	}

	.wizard {
		margin-top: 24px;
	}

	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
	}

	.side {
		display: grid;
		gap: 14px;
		align-content: start;
	}

	.lbl {
		font-weight: 700;
		margin-bottom: -6px;
	}

	textarea.ed {
		display: block;
		width: 100%;
		border: 0;
		min-height: 520px;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	.env td {
		vertical-align: middle;
	}

	.env td:first-child {
		white-space: nowrap;
		width: 34%;
	}

	.env td :global(.chip) {
		margin-left: 6px;
	}

	.rm {
		background: none;
		border: 0;
		font-size: 12px;
		color: var(--mu);
	}

	.add {
		margin-top: 14px;
	}
</style>
