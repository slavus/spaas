<script lang="ts">
	import {
		api,
		ApiError,
		describe,
		type Issue,
		type JobSnapshot,
		type ServiceDetail,
		type UpgradeHint,
		type UpgradeOptions,
		type UpgradePlan
	} from '../api';
	import { viewingAs } from '../access';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Code from '../ui/Code.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import JobSteps from '../ui/JobSteps.svelte';
	import {
		defaultContainer,
		fromTagOfJob,
		keptDirAttention,
		majorOf,
		newestTag,
		pgMajorAttention,
		registryStatus,
		upgradeAttention
	} from '../upgrade';

	/**
	 * Kartica Nadogradnja (mockup `svcUpgrade`): kontejner, nova verzija iz predmemorije tagova, backup prije, a
	 * koraci, diff composea i upozorenja iz `upgrade/plan` (nikad iz preglednika). Tijekom posla koraci uživo.
	 */
	interface Props {
		service: string;
		detail: ServiceDetail;
		/** oznaka „X dostupan“ s popisa: njen kontejner se nudi prvi */
		hint?: UpgradeHint | null;
		/** pažnja servisa (`ServiceSummary.attention`, s vrstom) */
		attention?: Issue[];
		/** način backupa servisa (efektivni) */
		backupMode: string;
		/** posao je završio ili je pažnja pregledana: detalj i sažetak se ponovno čitaju */
		onchanged: () => void | Promise<void>;
		debounceMs?: number;
		pollMs?: number;
	}

	let {
		service,
		detail,
		hint = null,
		attention = [],
		backupMode,
		onchanged,
		debounceMs = 300,
		pollMs = 1000
	}: Props = $props();

	let options = $state<UpgradeOptions | null>(null);
	let optionsError = $state<string | null>(null);
	let container = $state('');
	let tag = $state('');
	let backupBefore = $state(true);

	let plan = $state<UpgradePlan | null>(null);
	let planError = $state<string | null>(null);

	let refreshing = $state(false);
	let refreshError = $state<string | null>(null);

	let confirmStart = $state(false);
	let starting = $state(false);
	let startError = $state<string | null>(null);

	/** posao koji se prati: pokrenut ovdje ili zatečen (`activeJob`) */
	let jobId = $state<string | null>(null);
	let job = $state<JobSnapshot | null>(null);
	/** stari tag posla pokrenutog iz ove kartice (za poruku nakon povratka) */
	let startedFrom = $state<string | null>(null);

	/** praćenje posla je odustalo (posao više ne postoji ili se ne može dohvatiti) */
	let followError = $state<string | null>(null);
	/** nakon završenog posla: pregled se ne traži dok se ponuda tagova ne osvježi (stari tag je već primijenjen) */
	let reloadingOptions = $state(false);

	let dismissing = $state(false);
	let dismissError = $state<string | null>(null);

	let confirmRelease = $state(false);
	let releasing = $state(false);
	let releaseError = $state<string | null>(null);
	const pgAttention = $derived(pgMajorAttention(attention));
	const keptAttention = $derived(keptDirAttention(attention));
	let checkingKept = $state(false);
	let keptResult = $state<string | null>(null);

	/** stari direktoriji koje je admin ručno uklonio: kontroler provjerava na nodeu i briše njihovu pažnju */
	async function checkKept() {
		checkingKept = true;
		keptResult = null;
		try {
			const r = await api.dismissKeptDirs(service);
			keptResult =
				r.present.length > 0
					? t('nadogradnja.staroJosPostoji', { putanje: r.present.join(', ') })
					: t('nadogradnja.staroUklonjeno', { n: r.removed });
			await onchanged();
		} catch (e) {
			keptResult = describe(e);
		} finally {
			checkingKept = false;
		}
	}

	const current = $derived(options?.containers.find((c) => c.container === container));
	const upAttention = $derived(upgradeAttention(attention));
	const running = $derived(
		jobId !== null && followError === null && (job === null || job.status === 'running')
	);
	/** uzastopne greške dohvata posla nakon kojih praćenje odustaje */
	const MAX_FOLLOW_FAILURES = 10;
	/** upozorenja koja pokretanje odbija (kontroler vraća 422) */
	const blocking = $derived(
		(plan?.warnings ?? []).some((w) => w.code === 'SERVICE_NOT_IN_SYNC' || w.code === 'BACKUP_RUNNING')
	);
	const canStart = $derived(
		!!tag && plan !== null && planError === null && !blocking && !starting && !running && !detail.busy
	);

	// zatečen posao (npr. pokrenut u drugoj kartici preglednika) prati se uživo
	$effect(() => {
		const active = detail.activeJob?.id ?? null;
		if (active && active !== jobId) {
			jobId = active;
			job = null;
			// tuđi posao: stari tag iz naslova, ne iz posla pokrenutog ovdje
			startedFrom = null;
			followError = null;
		}
	});

	$effect(() => {
		void loadOptions(true);
	});

	async function loadOptions(pick: boolean) {
		try {
			const o = await api.upgrades(service);
			options = o;
			optionsError = null;
			if (pick || !o.containers.some((c) => c.container === container)) {
				container = defaultContainer(o, hint);
				tag = newestTag(o.containers.find((c) => c.container === container));
			}
			return o;
		} catch (e) {
			optionsError = describe(e);
			return null;
		}
	}

	function chooseContainer(name: string) {
		container = name;
		tag = newestTag(options?.containers.find((c) => c.container === name));
	}

	// pregled s kontrolera, s odgodom dok korisnik bira
	let seq = 0;
	$effect(() => {
		const req = { container, tag, backupBefore };
		const mine = ++seq;
		plan = null;
		planError = null;
		if (!req.tag || running || reloadingOptions) return;
		const timer = setTimeout(() => {
			api.upgradePlan(service, req).then(
				(p) => {
					if (mine === seq) plan = p;
				},
				(e) => {
					if (mine === seq) planError = describe(e);
				}
			);
		}, debounceMs);
		return () => clearTimeout(timer);
	});

	// praćenje posla dok radi; kraj osvježava detalj (ok) ili prikazuje ishod i log
	$effect(() => {
		const id = jobId;
		if (!id) return;
		let stop = false;
		let timer: ReturnType<typeof setTimeout> | undefined;
		let failures = 0;
		const finish = async () => {
			reloadingOptions = true;
			try {
				await onchanged();
			} catch {
				// detalj se osvježi pri sljedećem učitavanju; ishod posla ostaje prikazan
			}
			await loadOptions(true);
			reloadingOptions = false;
		};
		const tick = async () => {
			let snap: JobSnapshot | null = null;
			let gone = false;
			try {
				snap = await api.job(id);
				failures = 0;
			} catch (e) {
				// poslovi su u memoriji kontrolera: 404 nakon ponovnog pokretanja; ostalo je prolazna greška mreže
				gone = e instanceof ApiError && e.status === 404;
				failures++;
			}
			if (stop) return;
			if (gone || failures >= MAX_FOLLOW_FAILURES) {
				// jobId ostaje (zatečeni activeJob iz starog detalja ga ne pokreće ponovno), praćenje staje
				followError = t('nadogradnja.posaoNedostupan');
				await finish();
				return;
			}
			if (snap) job = snap;
			if (snap && snap.status !== 'running') {
				await finish();
				return;
			}
			timer = setTimeout(tick, pollMs);
		};
		void tick();
		return () => {
			stop = true;
			clearTimeout(timer);
		};
	});

	async function refresh() {
		refreshing = true;
		refreshError = null;
		try {
			await api.refreshUpgrades(service);
			// dohvat ide u pozadini: čita se predmemorija dok ne završi (najviše ~30 s)
			for (let i = 0; i < 15; i++) {
				await new Promise((r) => setTimeout(r, 2000));
				const o = await loadOptions(false);
				if (!o || !o.refreshing) break;
			}
		} catch (e) {
			refreshError = describe(e);
		} finally {
			refreshing = false;
		}
	}

	async function start() {
		confirmStart = false;
		starting = true;
		startError = null;
		try {
			const from = current?.currentTag ?? null;
			const r = await api.startUpgrade(service, { container, tag, backupBefore, expectedHead: detail.head });
			startedFrom = from;
			job = null;
			followError = null;
			jobId = r.jobId;
		} catch (e) {
			startError = describe(e);
		} finally {
			starting = false;
		}
	}

	async function dismiss() {
		dismissing = true;
		dismissError = null;
		try {
			await api.dismissUpgradeAttention(service);
			await onchanged();
		} catch (e) {
			dismissError = describe(e);
		} finally {
			dismissing = false;
		}
	}

	async function release(typed: string) {
		confirmRelease = false;
		releasing = true;
		releaseError = null;
		try {
			// ime servisa upisuje korisnik u dijalogu; kontroler ga provjerava (CONFIRM_MISMATCH)
			await api.releasePgMajor(service, typed);
			await onchanged();
		} catch (e) {
			releaseError = describe(e);
		} finally {
			releasing = false;
		}
	}

	const rolledBackTag = $derived(job ? (startedFrom ?? fromTagOfJob(job.title)) : null);

	/** Stanje zadnje nadogradnje za ovaj posao (`upgrade_run`); null dok detalj ne zna za njega. */
	const runState = $derived(
		jobId && detail.lastUpgrade?.job === jobId ? detail.lastUpgrade.state : null
	);

	/** Potvrda pokretanja: zastoj nove glavne verzije Postgresa i isključen backup se navode izričito. */
	const startQuestion = $derived(
		[
			t('nadogradnja.potvrda', { kontejner: container, servis: service, od: current?.currentTag ?? '', do: tag }),
			plan?.pgMajor && current?.currentTag
				? t('nadogradnja.potvrdaPg', {
						od: majorOf(current.currentTag),
						do: majorOf(tag),
						zastoj:
							plan.downtimeMinutes != null
								? t('nadogradnja.potvrdaPgZastoj', { n: plan.downtimeMinutes })
								: t('nadogradnja.potvrdaPgZastojNepoznat')
					})
				: null,
			plan && !plan.backupBefore ? t('nadogradnja.potvrdaBezBackupa') : null
		]
			.filter((s) => s !== null)
			.join(' ')
	);

	/** „prikaži kao“: pregled bez izmjena (kartica se bez `svc.upgrade` ni ne prikazuje) */
	const readOnly = $derived(viewingAs(session.me));
</script>

{#if upAttention.length > 0}
	<div class="note bad attn" role="alert">
		<b>{t('nadogradnja.pazanjaNaslov')}</b>
		{#each upAttention as a (a)}<div>{a}</div>{/each}
		<div class="btns"><Btn disabled={dismissing || readOnly} onclick={dismiss}>{t('nadogradnja.pregledano')}</Btn></div>
		{#if dismissError}<div role="alert">{dismissError}</div>{/if}
	</div>
{/if}

{#if pgAttention.length > 0}
	<div class="note bad attn" role="alert">
		<b>{t('nadogradnja.pgNaslov')}</b>
		{#each pgAttention as a (a)}<div>{a}</div>{/each}
		{#if !running}
			<!-- dok posao radi, podaci se još premještaju: puštanje se ne nudi -->
			<div class="btns">
				<Btn variant="danger" disabled={releasing || readOnly} onclick={() => (confirmRelease = true)}
					>{t('nadogradnja.pgPusti')}</Btn
				>
			</div>
		{/if}
		{#if releaseError}<div role="alert">{releaseError}</div>{/if}
	</div>
{/if}

{#if keptAttention.length > 0}
	<div class="note attn" role="status">
		<b>{t('nadogradnja.staroNaslov')}</b>
		{#each keptAttention as a (a)}<div>{a}</div>{/each}
		<div class="btns">
			<Btn disabled={checkingKept || readOnly} onclick={checkKept}>{t('nadogradnja.staroProvjeri')}</Btn>
		</div>
		{#if keptResult}<div role="status">{keptResult}</div>{/if}
	</div>
{/if}

<Confirm
	open={confirmRelease}
	message={t('nadogradnja.pgPustiPotvrda', { servis: service, stanje: pgAttention.join(' ') })}
	confirmLabel={t('nadogradnja.pgPustiDa')}
	typeToConfirm={service}
	onconfirm={release}
	oncancel={() => (confirmRelease = false)}
/>

{#if running}
	<div class="gm">
		<div>
			<h3 class="s">{job?.title ?? detail.activeJob?.title ?? t('nadogradnja.uTijeku')}</h3>
			<JobSteps steps={job?.steps ?? []} />
		</div>
		<div class="stack">
			<div class="note info">{t('nadogradnja.izvodiSe', { node: detail.spec.node })}</div>
			<Btn variant="dark" href="/jobs/{jobId}">{t('nadogradnja.pratiPosao')}</Btn>
		</div>
	</div>
{:else}
	{#if followError}
		<div class="note outcome" role="status">{followError}</div>
	{/if}
	{#if job?.status === 'ok'}
		<div class="note info outcome" role="status">{t('nadogradnja.gotovo', { naslov: job.title })}</div>
	{:else if job?.status === 'failed' && runState === 'aborted'}
		<!-- posao je stao prije ikakve promjene (npr. skripta backupa, servis nije usklađen): nije kvar servisa -->
		<div class="note outcome" role="status">
			<b>{t('nadogradnja.nijePokrenuto')}</b>
			<JobSteps steps={job.steps} />
			<Code title={t('nadogradnja.log')} text={job.log} />
		</div>
	{:else if job?.status === 'rolled-back' || job?.status === 'failed'}
		<div class="note bad outcome" role="alert">
			<b>
				{#if job.status === 'failed' && runState === 'failed'}
					{t('nadogradnja.neuspjelo')}
				{:else if job.status === 'failed'}
					{t('nadogradnja.neuspjeloNepoznato')}
				{:else if rolledBackTag}
					{t('nadogradnja.vracenoNa', { tag: rolledBackTag })}
				{:else}
					{t('nadogradnja.vraceno')}
				{/if}
			</b>
			<JobSteps steps={job.steps} />
			<Code title={t('nadogradnja.log')} text={job.log} />
		</div>
	{/if}

	{#if detail.busy}
		<div class="note" role="status">{t('nadogradnja.zauzet', { razlog: detail.busy })}</div>
	{/if}

	{#if optionsError}
		<div class="note bad" role="alert">{optionsError}</div>
	{:else if options && options.containers.length === 0}
		<p class="empty">{t('nadogradnja.bezKontejnera')}</p>
	{:else if options}
		<div class="gm">
			<div>
				<div class="field">
					<label for="up-ctr">{t('nadogradnja.kontejner')}</label>
					<select
						id="up-ctr"
						value={container}
						onchange={(e) => chooseContainer((e.currentTarget as HTMLSelectElement).value)}
					>
						{#each options.containers as c (c.container)}
							<option value={c.container}
								>{c.container}: {c.image}{c.newer.length > 0 ? `  ${t('nadogradnja.imaNovije')}` : ''}</option
							>
						{/each}
					</select>
				</div>
				<div class="field">
					<label for="up-tag">{t('nadogradnja.novaVerzija')}</label>
					<div>
						<select id="up-tag" bind:value={tag} disabled={!current || current.newer.length === 0}>
							{#each current?.newer ?? [] as c, i (c.tag)}
								<option value={c.tag}
									>{c.tag}{i === (current?.newer.length ?? 0) - 1 ? `  ${t('nadogradnja.najnovija')}` : ''}</option
								>
							{:else}
								<option value="">{t('nadogradnja.nemaNovijih')}</option>
							{/each}
						</select>
						{#if current}
							<div class="reg">
								<span class="mu" class:bad={!!current.error}>{registryStatus(current)}</span>
								<button type="button" class="u link" disabled={refreshing} onclick={refresh}
									>{refreshing ? t('nadogradnja.provjeravam') : t('nadogradnja.provjeriSada')}</button
								>
							</div>
						{/if}
						{#if refreshError}<div class="note bad" role="alert">{refreshError}</div>{/if}
						{#if plan?.pgMajor && current?.currentTag}
							<div class="note pg" role="note">
								{t('nadogradnja.pgMajor', { od: majorOf(current.currentTag), do: majorOf(tag) })}
								{plan.downtimeMinutes != null
									? t('nadogradnja.pgZastoj', { n: plan.downtimeMinutes })
									: t('nadogradnja.pgZastojNepoznat')}
							</div>
						{/if}
					</div>
				</div>
				<div class="field">
					<span class="flabel"
						>{t('nadogradnja.backupPrije')}<small
							>{t('nadogradnja.backupNacin', { nacin: t(`backup.nacini.${backupMode}.naslov`) })}</small
						></span
					>
					<div>
						<label class="check">
							<input
								type="checkbox"
								checked={plan?.backupForced ? true : backupBefore}
								disabled={!!plan?.backupForced}
								onchange={(e) => (backupBefore = (e.currentTarget as HTMLInputElement).checked)}
							/>
							{t('nadogradnja.backupKvacica')}
						</label>
						{#if plan?.backupForced}<small class="mu why">{t('nadogradnja.backupObavezan')}</small>{/if}
					</div>
				</div>
				<div class="field top">
					<span class="flabel">{t('nadogradnja.koraci')}</span>
					<div>
						{#if plan}
							<JobSteps steps={plan.steps.map((name) => ({ name, status: 'pending' }))} />
						{:else if tag && !planError}
							<span class="mu">{t('nadogradnja.pregledUcitavam')}</span>
						{/if}
					</div>
				</div>
				{#each (plan?.warnings ?? []).filter((w) => w.code !== 'PG_MAJOR') as w (w.code)}
					<div class="note" role="note">{w.message}</div>
				{/each}
				{#if planError}<div class="note bad" role="alert">{planError}</div>{/if}
				{#if startError}<div class="note bad" role="alert">{startError}</div>{/if}
				<div class="btns go">
					<Btn variant="primary" disabled={!canStart || readOnly} onclick={() => (confirmStart = true)}
						>{t('nadogradnja.pokreni')}</Btn
					>
				</div>
			</div>
			<div class="stack">
				<Code
					title="services/{service}/compose.yml"
					text={plan ? plan.composeDiff : tag ? '' : t('nadogradnja.nemaNovijih')}
					diff={!!plan}
				/>
				<div class="note info"><b>{t('nadogradnja.povratak')}</b> {t('nadogradnja.povratakOpis')}</div>
			</div>
		</div>
	{/if}
{/if}

<Confirm
	open={confirmStart}
	message={startQuestion}
	confirmLabel={t('nadogradnja.potvrdaDa')}
	onconfirm={start}
	oncancel={() => (confirmStart = false)}
/>

<style>
	.gm {
		grid-template-columns: 1fr 420px;
	}

	.attn,
	.outcome {
		margin-bottom: 22px;
	}

	.outcome :global(.code) {
		margin-top: 12px;
	}

	.reg {
		margin-top: 6px;
		font-size: 12.5px;
		display: flex;
		flex-wrap: wrap;
		gap: 10px;
		align-items: baseline;
	}

	.reg .bad {
		color: var(--err);
	}

	.link {
		background: none;
		border: 0;
		padding: 0;
		font: inherit;
		cursor: pointer;
	}

	.pg {
		margin-top: 10px;
	}

	.why {
		display: block;
		margin-top: 4px;
	}

	.field.top {
		align-items: start;
	}

	.go {
		margin-top: 18px;
	}

	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
	}
</style>
