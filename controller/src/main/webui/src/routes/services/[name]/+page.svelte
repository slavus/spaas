<script lang="ts">
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { can, canCluster, viewingAs } from '#lib/access.ts';
	import {
		api,
		ApiError,
		ConflictError,
		describe,
		type ActionResult,
		type ContainerInfo,
		type EnvEntry,
		type SaveResponse,
		type ServiceDetail,
		type ServiceSummary
	} from '#lib/api.ts';
	import { rememberedJob, rememberJob } from '#lib/adopt.ts';
	import BackupTab from '#lib/backup/BackupTab.svelte';
	import AccessTab from '#lib/services/AccessTab.svelte';
	import TlsTab from '#lib/services/TlsTab.svelte';
	import { effectiveMode } from '#lib/backup/backup.ts';
	import UpgradeTab from '#lib/services/UpgradeTab.svelte';
	import ConvertWizard from '#lib/ConvertWizard.svelte';
	import ServiceLogs from '#lib/ServiceLogs.svelte';
	import { role } from '#lib/topology.ts';
	import BackupBanner from '#lib/services/BackupBanner.svelte';
	import BackupNow from '#lib/services/BackupNow.svelte';
	import CaddySnippet from '#lib/services/CaddySnippet.svelte';
	import DiskTree from '#lib/services/DiskTree.svelte';
	import ServiceMetrics from '#lib/services/ServiceMetrics.svelte';
	import PostInstallPending from '#lib/services/PostInstallPending.svelte';
	import UsageMeter from '#lib/services/UsageMeter.svelte';
	import { containerUsage } from '#lib/services/metrics.ts';
	import type { ServiceMetricsView } from '#lib/metrics.ts';
	import DriftBanner from '#lib/services/DriftBanner.svelte';
	import NotAppliedBanner from '#lib/services/NotAppliedBanner.svelte';
	import ComposeEditor from '#lib/services/ComposeEditor.svelte';
	import EnvEditor from '#lib/services/EnvEditor.svelte';
	import { short } from '#lib/format.ts';
	import { upgradeLabel } from '#lib/upgrade.ts';
	import { t } from '#lib/i18n/t.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import { refreshStatus, session } from '#lib/session.svelte.ts';
	import ServiceControls from '#lib/ServiceControls.svelte';
	import ServiceRelease from '#lib/services/ServiceRelease.svelte';
	import ServiceSettings from '#lib/services/ServiceSettings.svelte';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Deny from '#lib/ui/Deny.svelte';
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
	/** metrike kartice Pregled (grafovi, kontejneri, veličine na disku); null dok nisu učitane ili za drugi servis */
	let svcMetrics = $state<ServiceMetricsView | null>(null);
	$effect(() => {
		void name;
		svcMetrics = null;
	});

	// ?tab=backup (npr. s popisa backupa) otvara tu karticu, i pri navigaciji unutar aplikacije
	$effect(() => {
		const q = page.url.searchParams.get('tab');
		if (q) tab = q;
	});

	let drafts = $state<Drafts>({ compose: '', composeMessage: '', envRows: [], envFooter: null, envMessage: '' });

	let busy = $state(false);
	/** Compose kartica: commit i push bez primjene na nodeu */
	let commitOnly = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);
	/** nakon 409: učitavanje nove verzije zamjenjuje nacrt, pa se prvo traži potvrda */
	let confirmReload = $state(false);

	/** preuzet servis koji još nije usklađen: compose i .env nisu u spaasu nego u izvornom direktoriju */
	const adoption = $derived(
		detail?.spec.adoption && detail.spec.adoption.state !== 'managed' ? detail.spec.adoption : null
	);

	let wizard = $state(false);
	/** posao usklađivanja koji još radi (poznat samo ako je pokrenut iz ove kartice preglednika) */
	let convertJob = $state<string | null>(null);
	let confirmAbort = $state(false);
	let abortError = $state<string | null>(null);

	const dirty = $derived(detail !== null && drafts.compose !== detail.compose);
	/** prava na ovom servisu (u „prikaži kao“ gledanog korisnika); kontroler ih provjerava na svakom pozivu */
	const allowed = (perm: string) => can(session.me, perm, name);
	const readOnly = $derived(viewingAs(session.me));
	const led = { ok: 'ok', drift: 'drift', 'apply-failed': 'err', 'not-applied': 'drift' } as const;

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
		// „Samo commitaj“ vrijedi samo za Compose karticu; .env se uvijek primjenjuje
		const apply = !(kind === 'compose' && commitOnly);
		const req: { compose: string; env: EnvEntry[] | null; envFooter?: string | null; message: string } =
			kind === 'compose'
				? { compose: drafts.compose, env: null, message: drafts.composeMessage }
				: {
						compose: detail.compose,
						env: envForSave(drafts.envRows),
						envFooter: drafts.envFooter,
						message: drafts.envMessage
					};
		busy = true;
		result = null;
		saveError = null;
		try {
			result = await api.save(name, { spec: detail.spec, ...req, apply, expectedHead: detail.head });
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

	/**
	 * Kartica Backup ili Postavke spremila je app.yml (i možda compose): nacrt composea prati git ako nije mijenjan.
	 */
	async function onTabSaved(fresh: ServiceDetail) {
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

	/** Drift banner je riješen: ponovno se čita servis (nacrt composea se ne dira ako nije mijenjan). */
	async function refreshDetail() {
		await onTabSaved(await api.service(name));
	}

	/** Limiti iz composea ("0,5 CPU, 256 MB"); null znači da ih compose nema. */
	function limitText(c: ContainerInfo): string {
		const parts: string[] = [];
		if (c.cpus != null) parts.push(t('servisPostavke.cpuOznaka', { n: String(Math.round(c.cpus * 100) / 100).replace('.', ',') }));
		if (c.memoryMb != null) parts.push(t('servisPostavke.memorijaOznaka', { n: c.memoryMb }));
		return parts.length ? parts.join(', ') : t('servis.bezLimita');
	}

	const tabs = $derived(
		adoption
			? [
					{ id: 'pregled', label: t('servis.karticaPregled') },
					{ id: 'izvorne', label: t('preuzet.karticaIzvorne') },
					{ id: 'logovi', label: t('preuzet.karticaLogovi') },
					{ id: 'pristup', label: t('pristup.kartica') }
				]
			: [
					{ id: 'pregled', label: t('servis.karticaPregled') },
					{ id: 'compose', label: t('servis.karticaCompose') },
					{ id: 'env', label: t('servis.karticaEnv') },
					{ id: 'nadogradnja', label: t('nadogradnja.kartica') },
					{ id: 'backup', label: t('backup.kartica') },
					{ id: 'logovi', label: t('preuzet.karticaLogovi') },
					{ id: 'postavke', label: t('servisPostavke.kartica') },
					{ id: 'tls', label: t('tls.kartica') },
					{ id: 'pristup', label: t('pristup.kartica') }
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
			{#if detail?.busy}<Chip variant="primary">{detail.busy}</Chip>{/if}
		</h1>
	</div>
	{#if detail}
		<div class="meta">
			{#if detail.spec.domain}<b>{detail.spec.domain}</b>,{:else}<span class="mu">{t('servis.metaInterni')}</span>,{/if}
			{t('servis.metaNa')} <a class="u" href="/nodes/{detail.spec.node}">{detail.spec.node}</a>,
			{t('servis.metaKontejnera', { n: summary?.containers.length ?? 0 })}
		</div>
		{#if summary?.upgrade && !adoption && allowed('svc.upgrade')}
			{@const up = summary.upgrade}
			<span class="sp"></span>
			<span title={t('nadogradnja.gumbTitle', { tag: up.tag, kontejner: up.container })}>
				<Chip variant="dark">{upgradeLabel(up)}</Chip>
			</span>
			<Btn variant="primary" onclick={() => (tab = 'nadogradnja')}>{t('nadogradnja.gumb')}</Btn>
		{/if}
	{/if}
</div>

<!-- tijekom usklađivanja akcije bi dirale izvorni projekt dok se podaci kopiraju; kontroler ih i odbija -->
{#if detail && adoption?.state !== 'converting'}
	<div class="controls">
		<ServiceControls service={name} busyReason={detail.busy ?? null} />
		<!-- backup postoji samo za usklađene servise -->
		{#if !adoption}<BackupNow service={name} />{/if}
	</div>
{/if}

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
{:else if detail}
	{#if detail.unappliedCommit}
		<!-- „Samo commitaj“: razlika je očekivana; prihvaćanje stanja noda ne smije tiho poništiti commit -->
		<NotAppliedBanner
			service={name}
			commit={detail.unappliedCommit}
			diff={detail.drift?.diff ?? null}
			onresolved={refreshDetail}
		/>
	{:else if detail.drift}
		<DriftBanner
			service={name}
			diff={detail.drift.diff}
			files={detail.drift.files ?? []}
			acceptBlocked={detail.drift.acceptBlocked ?? null}
			onresolved={refreshDetail}
		/>
	{/if}
	{#if detail.busy && tab !== 'nadogradnja'}
		<!-- spremanje na ostalim karticama kontroler odbija (409 SERVICE_BUSY) dok posao traje -->
		<div class="note" role="status">{t('nadogradnja.zauzet', { razlog: detail.busy })}</div>
	{/if}
	{#if detail.lastBackup?.status === 'failed' && !adoption}
		<BackupBanner lastBackup={detail.lastBackup} onopen={() => (tab = 'backup')} />
	{/if}
	<Tabs {tabs} bind:active={tab}>
		{#if tab === 'pristup'}
			{#key name}<AccessTab service={name} team={detail.spec.labels?.tim ?? null} />{/key}
		{:else if adoption}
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
							<p class="mu desc">{t('servisPostavke.neuskladen')}</p>
							<div class="btns">
								{#if canCluster(session.me, 'node.manage')}
									<Btn variant="primary" disabled={wizard || readOnly} onclick={() => (wizard = true)}
										>{t('preuzet.uskladi')}</Btn
									>
								{/if}
							</div>
							{#if !wizard}<ServiceRelease service={name} project={adoption.project} />{/if}
						{/if}
						{#if adoption.state === 'converting'}
							{#if convertJob}
								<div class="btns"><Btn variant="dark" href="/jobs/{convertJob}">{t('preuzet.pratiPosao')}</Btn></div>
							{:else}
								<div class="note">
									{t('preuzet.vratiOpis')}
									<div class="btns abort">
										<Btn
											variant="danger"
											disabled={readOnly || !canCluster(session.me, 'node.manage')}
											onclick={() => (confirmAbort = true)}>{t('preuzet.vrati')}</Btn
										>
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
			{:else if allowed('svc.logs')}
				{#key name}
					<ServiceLogs
						service={name}
						containers={(summary?.containers ?? []).map((c) => c.name)}
						node={detail.spec.node}
						composePath={adoption.composeFiles.map((f) => `${adoption.sourceDir}/${f}`).join(' -f ') || null}
					/>
				{/key}
			{:else}
				<Deny perm="svc.logs" />
			{/if}
		{:else if tab === 'pregled'}
			<PostInstallPending service={name} attention={summary?.attention ?? []} />
			<ServiceMetrics service={name} bind:view={svcMetrics} />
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
								<th>{t('servisMetrike.cpuLimit')}</th>
								<th>{t('servisMetrike.ramLimit')}</th>
								<th>{t('servis.backup')}</th>
							</tr>
						</thead>
						<tbody>
							{#each summary?.containers ?? [] as c (c.name)}
								{@const u = containerUsage(svcMetrics, c.name)}
								<tr>
									<td>
										<b>{c.name}</b>
										<Chip variant="ghost">{t(`servis.uloga.${role(c, detail.spec.expose?.container)}`)}</Chip>
										{#if detail.spec.expose?.container === c.name}<Chip variant="dark">{t('servis.izlozen')}</Chip>{/if}
									</td>
									<td>{c.image}</td>
									<td data-testid="ctr-cpu">
										{#if u}<UsageMeter value={u.cpu} limit={u.cpuLimit} kind="cpu" />
										{:else}<span class="mu small-l">{limitText(c)}</span>{/if}
									</td>
									<td data-testid="ctr-mem">
										{#if u}<UsageMeter value={u.mem} limit={u.memLimit} kind="mem" />{:else}<span class="mu">–</span>{/if}
									</td>
									<td><Chip variant="ghost">{c.backup}</Chip></td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			</div>
			<div class="g2 below">
				<div>
					{#if detail.caddySnippet}<CaddySnippet snippet={detail.caddySnippet} />{/if}
				</div>
				<div>
					{#if detail.diskTree?.length}<DiskTree
							paths={detail.diskTree}
							dataBytes={svcMetrics ? svcMetrics.dataBytes : undefined}
							backupBytes={svcMetrics ? svcMetrics.backupBytes : undefined}
							duTs={svcMetrics?.duTs ?? null}
						/>{/if}
				</div>
			</div>
		{:else if tab === 'compose'}
			<ComposeEditor
				service={name}
				bind:compose={drafts.compose}
				bind:message={drafts.composeMessage}
				bind:commitOnly
				{dirty}
				{busy}
				appYml={detail.appYml}
				onsave={() => save('compose')}
				{feedback}
			/>
		{:else if tab === 'nadogradnja' && !allowed('svc.upgrade')}
			<Deny perm="svc.upgrade" />
		{:else if tab === 'nadogradnja'}
			{#key name}
				<UpgradeTab
					service={name}
					{detail}
					hint={summary?.upgrade ?? null}
					attention={summary?.attention ?? []}
					backupMode={effectiveMode(detail.spec.backup)}
					onchanged={refreshDetail}
				/>
			{/key}
		{:else if tab === 'backup'}
			{#key name}
				<BackupTab service={name} {detail} containers={summary?.containers ?? []} onsaved={onTabSaved} />
			{/key}
		{:else if tab === 'logovi'}
			{#if allowed('svc.logs')}
				{#key name}
					<ServiceLogs
						service={name}
						containers={(summary?.containers ?? []).map((c) => c.name)}
						node={detail.spec.node}
						composePath={detail.diskTree?.find((p) => p.endsWith('/compose.yml')) ?? null}
					/>
				{/key}
			{:else}<Deny perm="svc.logs" />{/if}
		{:else if tab === 'tls'}
			{#key name}
				<TlsTab service={name} />
			{/key}
		{:else if tab === 'postavke'}
			{#key name}
				<ServiceSettings
					service={name}
					{detail}
					containers={summary?.containers ?? []}
					baseDomain={session.status?.baseDomain ?? ''}
					onsaved={onTabSaved}
				/>
			{/key}
		{:else}
			<EnvEditor
				service={name}
				node={detail.spec.node}
				head={detail.head}
				loaded={detail.env}
				bind:rows={drafts.envRows}
				bind:footer={drafts.envFooter}
				bind:message={drafts.envMessage}
				{busy}
				onsave={() => save('env')}
				{feedback}
			/>
		{/if}
	</Tabs>
{/if}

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
	.controls {
		margin: -6px 0 18px;
		display: flex;
		flex-wrap: wrap;
		align-items: center;
		gap: 10px;
	}

	.below {
		margin-top: 24px;
	}

	h1 :global(.led) {
		width: 14px;
		height: 14px;
		vertical-align: 6px;
		margin-inline-end: 6px;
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
		margin-inline-start: 8px;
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

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}
</style>
