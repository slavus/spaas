<script lang="ts">
	import { goto } from '$app/navigation';
	import {
		api,
		ConflictError,
		describe,
		type BackupPlan,
		type BackupTarget,
		type ContainerInfo,
		type Keep,
		type SaveResponse,
		type ServiceDetail,
		type Snapshot
	} from '../api';
	import { can, viewingAs } from '../access';
	import { short, when } from '../format';
	import { t } from '../i18n/t';
	import SaveFeedback from '../SaveFeedback.svelte';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Code from '../ui/Code.svelte';
	import Deny from '../ui/Deny.svelte';
	import Led from '../ui/Led.svelte';
	import Slider from '../ui/Slider.svelte';
	import {
		backupForSave,
		bytes,
		changedStrategies,
		DEFAULT_KEEP,
		draftChanged,
		duration,
		hasDatabase,
		imageTag,
		initialDraft,
		MODES,
		RETENTION,
		SCHEDULES,
		setBackupLabel,
		STRATEGIES,
		treeText,
		type BackupDraft
	} from './backup';
	import RestoreDialog from './RestoreDialog.svelte';

	/**
	 * Kartica Backup usklađenog servisa: plan backupa (način, strategije, hookovi, raspored, retencija, provjera) sprema
	 * se kao `backup` u app.yml i labele `spaas.backup` u composeu, kroz isti PUT kao i ostale kartice.
	 */
	interface Props {
		service: string;
		detail: ServiceDetail;
		containers: ContainerInfo[];
		/** nakon spremanja: svježi detalj servisa (novi HEAD, compose) */
		onsaved: (fresh: ServiceDetail) => void;
	}

	let { service, detail, containers, onsaved }: Props = $props();

	/** plan, „Backup sada“ i provjera traže `svc.backup`, vraćanje `svc.restore`; u „prikaži kao“ sve onemogućeno */
	const canBackup = $derived(can(session.me, 'svc.backup', service));
	const canRestore = $derived(can(session.me, 'svc.restore', service));
	const readOnly = $derived(viewingAs(session.me));

	/** glavni kontejner: izložen preko Caddyja, inače prvi u composeu */
	const mainContainer = $derived(detail.spec.expose?.container ?? containers[0]?.name ?? null);

	/** image glavnog kontejnera u trenutku snimke (stare snimke ga nemaju) */
	function mainImage(s: Snapshot): string | null {
		const images = s.images ?? {};
		return (mainContainer && images[mainContainer]) || Object.values(images)[0] || null;
	}

	let target = $state<BackupTarget | null>(null);
	let plan = $state<BackupPlan | null>(null);
	let planError = $state<string | null>(null);
	let snapshots = $state<Snapshot[] | null>(null);
	let snapshotsError = $state<string | null>(null);

	let initial = $state<BackupDraft | null>(null);
	let draft = $state<BackupDraft | null>(null);

	let busy = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);
	let labelError = $state<string | null>(null);
	let jobError = $state<string | null>(null);
	/** plan je spremljen, ali ponovno učitavanje nije uspjelo */
	let reloadError = $state<string | null>(null);
	let showShell = $state(false);
	let restoreTs = $state<string | null>(null);

	const defaults = $derived<Keep>(target?.defaults ?? DEFAULT_KEEP);
	const dirty = $derived(draft !== null && initial !== null && draftChanged(draft, initial));
	const defaultVerify = $derived(draft ? hasDatabase(Object.values(draft.strategies)) : false);

	$effect(() => {
		load(service);
	});

	async function load(name: string) {
		const [tgt] = await Promise.allSettled([api.backupTarget(), loadPlan(name), loadSnapshots(name)]);
		// bez cilja (ili kad se ne može pročitati) vrijedi zadana retencija
		target = tgt.status === 'fulfilled' ? tgt.value : null;
		initial = initialDraft(detail.spec.backup, containers, target?.defaults ?? DEFAULT_KEEP);
		draft = structuredClone($state.snapshot(initial));
	}

	async function loadPlan(name: string) {
		planError = null;
		try {
			plan = await api.backupPlan(name);
		} catch (e) {
			plan = null;
			planError = describe(e);
		}
	}

	async function loadSnapshots(name: string) {
		snapshotsError = null;
		try {
			snapshots = await api.snapshots(name);
		} catch (e) {
			snapshotsError = describe(e);
		}
	}

	async function save() {
		if (!draft || !initial) return;
		result = null;
		saveError = null;
		labelError = null;
		let compose = detail.compose;
		for (const [container, strategy] of changedStrategies(draft, initial)) {
			const next = setBackupLabel(compose, container, strategy);
			if (next === null) {
				labelError = t('backup.labelaNijeNadena', { kontejner: container });
				return;
			}
			compose = next;
		}
		const backup = backupForSave(detail.spec.backup, draft, initial, defaults);
		const strategies = { ...draft.strategies };
		busy = true;
		reloadError = null;
		try {
			result = await api.save(service, {
				spec: { ...detail.spec, backup },
				compose,
				env: null,
				message: t('backup.porukaPlan', { ime: service }),
				apply: true,
				expectedHead: detail.head
			});
		} catch (e) {
			saveError = e;
			busy = false;
			return;
		}
		// spremljeno je; neuspjelo ponovno učitavanje nije neuspjelo spremanje
		try {
			const fresh = await reload();
			// strategije iz upravo spremljenog composea, ne iz sažetka koji može kasniti
			const cs = fresh.containers.map((c) => ({ ...c, backup: strategies[c.name] ?? c.backup }));
			initial = initialDraft(fresh.detail.spec.backup, cs, defaults);
			draft = structuredClone($state.snapshot(initial));
			await loadPlan(service);
		} catch (e) {
			reloadError = e instanceof Error ? e.message : String(e);
		} finally {
			busy = false;
		}
	}

	/** Svježi detalj i kontejneri servisa; roditelj dobiva novi detalj (HEAD, compose). */
	async function reload(): Promise<{ detail: ServiceDetail; containers: ContainerInfo[] }> {
		const [fresh, all] = await Promise.all([api.service(service), api.services()]);
		onsaved(fresh);
		return { detail: fresh, containers: all.find((s) => s.name === service)?.containers ?? containers };
	}

	/** Nakon 409: nova verzija iz gita postaje osnova, a korisnikov nacrt ostaje (spremanje šalje razliku). */
	async function reloadAfterConflict() {
		if (!draft) return;
		busy = true;
		try {
			const fresh = await reload();
			const kept = $state.snapshot(draft) as BackupDraft;
			initial = initialDraft(fresh.detail.spec.backup, fresh.containers, defaults);
			draft = {
				...kept,
				strategies: Object.fromEntries(fresh.containers.map((c) => [c.name, kept.strategies[c.name] ?? c.backup]))
			};
			saveError = null;
			result = null;
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}

	async function startJob(run: () => Promise<{ jobId: string }>) {
		jobError = null;
		try {
			const r = await run();
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			jobError = describe(e);
		}
	}

	function imageName(image: string): string {
		return image.slice(image.lastIndexOf('/') + 1);
	}

	/** Što kontejner pridonosi snimci u odabranom načinu. */
	function stores(container: string, strategy: string, mode: string): string {
		if (strategy === 'none') return t('backup.sprema.none');
		if (mode === 'full-stop') return t('backup.sprema.hladno');
		return t(`backup.sprema.${strategy}`, { k: container });
	}

	const SCHEDULE_KEYS: Record<string, string> = {
		'': 'zadano',
		'0 * * * *': 'sat',
		'0 */6 * * *': 'sest',
		'0 */12 * * *': 'dvanaest',
		'0 3 * * *': 'dnevno'
	};

	const steps = $derived(draft && plan ? (plan.stepsByMode[draft.mode] ?? plan.steps) : []);
	const onlineFiles = $derived(draft ? Object.values(draft.strategies).includes('files') : false);
	const location: Record<string, string> = {
		local: 'backup.gdje.local',
		offsite: 'backup.gdje.offsite',
		both: 'backup.gdje.both'
	};

	function retentionLabel(key: keyof Keep, v: number): string {
		return v === 0 ? t('backup.zadanoIzCilja', { n: defaults[key] }) : String(v);
	}

	const retention: { key: keyof Keep; label: string; sub: string }[] = $derived([
		{ key: 'local', label: 'backup.zadrziLokalno', sub: t('backup.zadrziLokalnoOpis', { node: detail.spec.node }) },
		{ key: 'daily', label: 'backup.zadrziDnevno', sub: t('backup.offsite') },
		{ key: 'weekly', label: 'backup.zadrziTjedno', sub: t('backup.offsite') },
		{ key: 'monthly', label: 'backup.zadrziMjesecno', sub: t('backup.offsite') }
	]);
</script>

{#if draft}
	<div class="bk">
		<div class="left">
			<h3 class="s">{t('backup.nacin')}</h3>
			<div class="opts">
				{#each MODES as m (m)}
					<label class="opt">
						<input type="radio" name="bk-mode" value={m} bind:group={draft.mode} />
						<b
							>{t(`backup.nacini.${m}.naslov`)}
							{#if m === 'online' && onlineFiles}<Chip variant="ghost">{t('backup.datotekeDokRadi')}</Chip>{/if}</b
						>
						<small>{t(`backup.nacini.${m}.opis`)}</small>
					</label>
				{/each}
			</div>

			<h3 class="s">{t('backup.strategije')} <span class="mu sub">{t('backup.strategijeOpis')}</span></h3>
			<table class="tight">
				<thead>
					<tr>
						<th>{t('backup.kontejner')}</th>
						<th>{t('backup.image')}</th>
						<th class="w-sel">{t('backup.strategija')}</th>
						<th>{t('backup.sprema.naslov')}</th>
					</tr>
				</thead>
				<tbody>
					{#each containers as c (c.name)}
						<tr>
							<td><b class="ctr">{c.name}</b></td>
							<td class="mu">{imageName(c.image)}</td>
							<td>
								<select
									aria-label={t('backup.strategijaZa', { kontejner: c.name })}
									bind:value={draft.strategies[c.name]}
								>
									{#each STRATEGIES as s (s)}
										<option value={s}>{s}{s === c.detected ? ` ${t('backup.prepoznato')}` : ''}</option>
									{/each}
								</select>
							</td>
							<td class="mu small">{stores(c.name, draft.strategies[c.name], draft.mode)}</td>
						</tr>
					{/each}
				</tbody>
			</table>

			<div class="fields">
				<div class="field">
					<label for="bk-pre">{t('backup.prije')}<small>{t('backup.hookOpis')}</small></label>
					<textarea
						id="bk-pre"
						class="hook"
						rows="2"
						spellcheck="false"
						placeholder={t('backup.prijePrimjer')}
						bind:value={draft.pre}
					></textarea>
				</div>
				<div class="field">
					<label for="bk-post">{t('backup.poslije')}<small>{t('backup.hookOpis')}</small></label>
					<textarea
						id="bk-post"
						class="hook"
						rows="2"
						spellcheck="false"
						placeholder={t('backup.poslijePrimjer')}
						bind:value={draft.post}
					></textarea>
				</div>
				<div class="field">
					<label for="bk-sched">{t('backup.raspored')}<small>{t('backup.rasporedOpis')}</small></label>
					<select id="bk-sched" bind:value={draft.schedule}>
						{#each SCHEDULES as s (s)}
							<option value={s}>{t(`backup.rasporedi.${SCHEDULE_KEYS[s]}`, { cron: s })}</option>
						{/each}
						{#if !SCHEDULES.includes(draft.schedule)}
							<option value={draft.schedule}>{t('backup.rasporedVlastiti', { cron: draft.schedule })}</option>
						{/if}
					</select>
				</div>
				{#each retention as r (r.key)}
					<div class="field">
						<!-- svaki klizač ima vlastiti aria-label; oznaka polja je vizualna -->
						<span class="flabel">{t(r.label)}<small>{r.sub}</small></span>
						<Slider
							bind:value={draft.keep[r.key]}
							min={RETENTION[r.key].min}
							max={RETENTION[r.key].max}
							label={retentionLabel(r.key, draft.keep[r.key])}
							ariaLabel={t(r.label)}
						/>
					</div>
				{/each}
				<div class="field">
					<span class="flabel">{t('backup.provjera')}<small>{t('backup.provjeraPod')}</small></span>
					<label class="check">
						<input type="checkbox" bind:checked={draft.verify} />
						<span
							>{t('backup.provjeraOpis')}
							<span class="mu">{defaultVerify ? t('backup.provjeraZadanoDa') : t('backup.provjeraZadanoNe')}</span></span
						>
					</label>
				</div>
			</div>

			{#if canBackup}
				<div class="btns actions">
					<Btn variant="dark" disabled={busy || !dirty || readOnly} onclick={save}
						>{busy ? t('servis.spremam') : t('backup.spremiPlan')}</Btn
					>
					<Btn disabled={readOnly} onclick={() => startJob(() => api.runBackup(service))}>{t('backup.sada')}</Btn>
					<button
						type="button"
						class="u linkbtn"
						disabled={readOnly}
						onclick={() => startJob(() => api.verifyBackup(service))}>{t('backup.provjeriSada')}</button
					>
					{#if dirty}<span class="mu small">{t('backup.nespremljeno')}</span>{/if}
				</div>
			{:else}
				<Deny perm="svc.backup" />
			{/if}
			<div class="fb">
				{#if labelError}<div class="note bad" role="alert">{labelError}</div>{/if}
				<SaveFeedback {result} error={saveError} />
				{#if saveError instanceof ConflictError && !saveError.busy}
					<div><Btn disabled={busy} onclick={reloadAfterConflict}>{t('servis.ucitajNovo')}</Btn></div>
				{/if}
				{#if reloadError}
					<div class="note" role="alert"><b>{t('backup.osvjezavanjePalo')}</b>{reloadError}</div>
				{/if}
				{#if jobError}<div class="note bad" role="alert">{jobError}</div>{/if}
			</div>
		</div>

		<div class="right">
			{#if planError}
				<div class="note bad" role="alert"><b>{t('backup.planGreska')}</b>{planError}</div>
			{:else if plan}
				<Code
					title={t('backup.koraci', { nacin: t(`backup.nacini.${draft.mode}.naslov`) })}
					meta={t(`backup.zastoj.${draft.mode}`)}
				>
					{#snippet tools()}
						<label class="sw"><input type="checkbox" bind:checked={showShell} /> {t('backup.prikaziShell')}</label>
					{/snippet}
					<ol class="steps">
						{#each steps as s, i (i)}
							<li>
								<span class="n">{String(i + 1).padStart(2, '0')}</span>
								<span class="k k-{s.kind}">{s.kind}</span>
								<span class="d">{s.description}</span>
								{#if showShell}<pre class="sh-cmd">{s.shell}</pre>{/if}
							</li>
						{/each}
					</ol>
				</Code>
				{#if dirty}<p class="mu small hint">{t('backup.koraciIzGita', { commit: short(plan.commit) })}</p>{/if}
				<Code
					title={t('backup.izgledSnimke')}
					meta={draft.mode === plan.mode ? t('backup.dedup') : t('backup.stabloZa', { nacin: plan.mode })}
					text={treeText(`/backups/${service}/<vrijeme>`, plan.snapshotTree)}
				/>
			{:else}
				<p class="mu">{t('backup.ucitavam')}</p>
			{/if}
		</div>
	</div>

	<h3 class="s snaps">
		{t('backup.snimke')}
		{#if snapshots}<span class="mu sub">{t('backup.snimkeBroj', { n: snapshots.length })}</span>{/if}
	</h3>
	{#if snapshotsError}
		<div class="note bad" role="alert">{snapshotsError}</div>
	{:else if snapshots && snapshots.length === 0}
		<p class="empty">{t('backup.snimkePrazno')}</p>
	{:else if snapshots}
		<table class="tight">
			<thead>
				<tr>
					<th class="w-led"></th>
					<th>{t('backup.vrijeme')}</th>
					<th>{t('backup.povod')}</th>
					<th>{t('backup.nacin')}</th>
					<th>{t('backup.snimkaImage')}</th>
					<th>{t('backup.velicina')}</th>
					<th>{t('backup.trajanje')}</th>
					<th>{t('backup.commit')}</th>
					<th>{t('backup.gdje.naslov')}</th>
					<th>{t('backup.provjera')}</th>
					<th></th>
				</tr>
			</thead>
			<tbody>
				{#each snapshots as s (s.ts)}
					{@const ok = s.status === 'ok'}
					<tr>
						<td><Led state={ok ? 'ok' : 'err'} title={s.status} /></td>
						<td><time datetime={s.ts}>{when(s.ts)}</time></td>
						<td class="mu">
							{#if !ok}<span class="bad-t">{t('backup.neuspjeliPokusaj')}</span>{#if s.reason}, {/if}{/if}
							{#if s.reason}{t(`backup.povodi.${s.reason}`)}{:else if ok}{t('backup.crtica')}{/if}
						</td>
						<td class="mu">{s.mode ?? t('backup.crtica')}</td>
						<td class="mu">
							{#if mainImage(s)}<code title={mainImage(s)}>{imageTag(mainImage(s))}</code>{:else}{t('backup.crtica')}{/if}
						</td>
						<td>{ok ? bytes(s.sizeBytes) : t('backup.crtica')}</td>
						<td class="mu">{duration(s.durationSec)}</td>
						<td class="mu"><code>{short(s.commit) || t('backup.crtica')}</code></td>
						<td class="mu">{t(location[s.location] ?? s.location)}</td>
						<td>
							{#if s.verified}<span class="ok-t">{t('backup.provjerena')}</span>{:else}<span class="mu">{t('backup.crtica')}</span>{/if}
						</td>
						<td class="end">
							{#if ok && canRestore}
								<button
									type="button"
									class="u linkbtn"
									disabled={readOnly}
									aria-label={t('backup.vratiSnimku', { vrijeme: when(s.ts) })}
									onclick={() => (restoreTs = s.ts)}>{t('backup.vrati')}</button
								>
							{:else if ok}
								<span class="mu">{t('backup.crtica')}</span>
							{:else}
								<span class="bad-t">{t('backup.nijeUspio')}</span>
							{/if}
						</td>
					</tr>
				{/each}
			</tbody>
		</table>
	{/if}
{:else}
	<p class="mu">{t('backup.ucitavam')}</p>
{/if}

{#if restoreTs}
	<RestoreDialog
		{service}
		node={detail.spec.node}
		nodes={session.status?.nodes ?? [detail.spec.node]}
		ts={restoreTs}
		onclose={() => (restoreTs = null)}
	/>
{/if}

<style>
	.bk {
		display: grid;
		grid-template-columns: minmax(0, 1fr) minmax(0, 470px);
		gap: 30px;
		align-items: start;
	}

	@media (max-width: 1100px) {
		.bk {
			grid-template-columns: minmax(0, 1fr);
		}
	}

	h3.s {
		font-size: 14px;
		margin: 0 0 10px;
	}

	h3.s .sub {
		font-weight: 400;
		font-size: 12.5px;
		margin-inline-start: 6px;
	}

	.left > .opts,
	.left > table {
		margin-bottom: 24px;
	}

	.opt :global(.chip) {
		margin-inline-start: 6px;
		vertical-align: 1px;
	}

	.w-sel {
		width: 240px;
	}

	.ctr {
		font-weight: 500;
	}

	.small {
		font-size: 12px;
	}

	.fields {
		border-top: 2px solid var(--ink);
	}

	.flabel {
		font-weight: 500;
	}

	.flabel small {
		display: block;
		font-weight: 400;
		color: var(--mu);
		font-size: 12px;
	}

	textarea.hook {
		font-size: 12.5px;
		resize: vertical;
		min-height: 40px;
	}

	.actions {
		margin-top: 18px;
	}

	.fb {
		display: grid;
		gap: 10px;
		margin-top: 14px;
	}

	.fb:empty {
		display: none;
	}

	.linkbtn {
		background: none;
		border: 0;
		font-size: 13px;
		color: var(--ink);
	}

	.right {
		display: grid;
		gap: 22px;
		position: sticky;
		top: 16px;
	}

	.steps {
		list-style: none;
		padding: 10px 14px 12px;
		max-height: 560px;
		overflow: auto;
	}

	.steps li {
		display: grid;
		grid-template-columns: 26px 74px 1fr;
		column-gap: 6px;
		align-items: baseline;
	}

	.n {
		color: var(--scrmu);
	}

	.k {
		color: #8fb8de;
	}

	.k-stop,
	.k-start {
		color: #f0a868;
	}

	.k-dump {
		color: #a6f0d8;
	}

	.k-hook {
		color: #e7c46b;
	}

	.k-offsite,
	.k-prune {
		color: #c6a6f0;
	}

	.d {
		overflow-wrap: anywhere;
	}

	.sh-cmd {
		grid-column: 2 / -1;
		font: 11.5px/1.55 var(--mono);
		color: var(--scrmu);
		white-space: pre-wrap;
		overflow-wrap: anywhere;
		border-inline-start: 2px solid var(--scr2);
		padding-block: 2px 6px;
		padding-inline: 10px 0;
		margin: 2px 0 6px;
	}

	.sw {
		display: inline-flex;
		gap: 6px;
		align-items: center;
		cursor: pointer;
		color: var(--scrtx);
	}

	.sw input {
		accent-color: var(--or);
	}

	.hint {
		margin-top: -14px;
	}

	.snaps {
		margin-top: 30px !important;
	}

	.w-led {
		width: 24px;
	}

	.end {
		text-align: end;
	}
</style>
