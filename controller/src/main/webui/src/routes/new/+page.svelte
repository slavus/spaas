<script lang="ts">
	import { templateDescription } from '#lib/builtinText.ts';
	import { onDestroy, onMount } from 'svelte';
	import { pollJob } from '#lib/adopt.ts';
	import {
		api,
		ApiError,
		ConflictError,
		type EnvEntry,
		type ImportResponse,
		type JobSnapshot,
		type NodeSummary,
		type TemplateDetail,
		type TemplateInfo,
		type WizardCreated,
		type WizardPreview,
		type WizardRequest
	} from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { gb, placement } from '#lib/nodes/nodes.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import DnsWarning from '#lib/services/DnsWarning.svelte';
	import { canCluster } from '#lib/access.ts';
	import { teamsOf } from '#lib/services/list.ts';
	import { wizardDomain } from '#lib/services/settings.ts';
	import { blockingWarnings, nameProblem } from '#lib/services/wizard.ts';
	import { refreshStatus, session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import JobSteps from '#lib/ui/JobSteps.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/** Čarobnjak u četiri koraka (spec 17): izvor, osnovno, smještaj, pregled; stvaranje tek nakon pregleda. */
	const CUSTOM = '';
	/** uvoz samo provjerava ime; pravo ime bira se u koraku Osnovno */
	const IMPORT_NAME = 'novi-servis';

	let step = $state(1);

	// 1. izvor
	let templates = $state<TemplateInfo[] | null>(null);
	let templatesError = $state<unknown>(null);
	/** id predloška, CUSTOM za vlastiti compose, null dok ništa nije izabrano */
	let source = $state<string | null>(null);
	let detail = $state<TemplateDetail | null>(null);
	let compose = $state('');
	let imported = $state<ImportResponse | null>(null);
	let importError = $state<unknown>(null);

	// 2. osnovno
	let name = $state('');
	let expose = $state(true);
	let subdomain = $state('');
	let existing = $state<string[]>([]);
	/** tim (`labels.tim`): opseg dodjela; prazno je servis bez tima */
	let team = $state('');
	let teams = $state<string[]>([]);
	/**
	 * `svc.create` na klasteru: slobodan unos tima (i bez tima). Inače kontroler dopušta samo timove iz dodjela
	 * (`me.createTeams`), pa se bira među njima, s prvim unaprijed izabranim.
	 */
	const anyTeam = $derived(canCluster(session.me, 'svc.create'));
	const createTeams = $derived(session.me?.createTeams ?? []);
	$effect(() => {
		if (!anyTeam && !createTeams.includes(team)) team = createTeams[0] ?? '';
	});

	// 3. smještaj
	let node = $state('');
	let summaries = $state<NodeSummary[] | null>(null);

	// 4. pregled
	let preview = $state<WizardPreview | null>(null);
	let previewError = $state<unknown>(null);
	let allowDraft = $state(false);
	let message = $state('');
	let apply = $state(true);
	let result = $state<WizardCreated | null>(null);
	let saveError = $state<unknown>(null);
	let busy = $state(false);
	/** posao nakon instalacije (HTTPS, postInstall, prvi backup) koji ekran rezultata prati */
	let followUp = $state<JobSnapshot | null>(null);
	let stopFollow: (() => void) | null = null;
	/** lozinke preuzete ponovno nakon izgubljenog odgovora */
	let recovered = $state<EnvEntry[] | null>(null);
	let recoverError = $state<unknown>(null);

	onDestroy(() => stopFollow?.());

	const base = $derived(session.status?.baseDomain ?? '');
	const chosen = $derived(templates?.find((x) => x.id === source) ?? null);
	const draft = $derived(chosen?.status === 'draft');
	/** izloženi kontejner koji servis može imati (iz predloška ili iz uvoza) */
	const exposable = $derived(
		source === CUSTOM
			? imported?.exposedContainer && imported.exposedPort
				? { container: imported.exposedContainer, port: imported.exposedPort }
				: null
			: (detail?.expose ?? null)
	);
	/** predložak koristi ${domain}: bez domene se ne može stvoriti, pa „Izloži“ ostaje uključen */
	const domainRequired = $derived(source !== CUSTOM && chosen?.requiresDomain === true && exposable !== null);
	const exposed = $derived((expose || domainRequired) && exposable !== null);
	const domain = $derived(exposed ? wizardDomain(subdomain || name, base) : null);
	const problem = $derived(nameProblem(name, existing));
	const sourceReady = $derived(source === CUSTOM ? imported !== null : source !== null && detail !== null);
	const blocking = $derived(preview ? blockingWarnings(preview.warnings, allowDraft) : []);

	const place = $derived(summaries ? placement(summaries, session.status?.allowServicesOnEdge ?? false) : null);
	const nodes = $derived(place ? place.choices.map((c) => c.name) : (session.status?.nodes ?? []));
	const selectedEdge = $derived(place?.choices.find((c) => c.name === node)?.edge ?? false);
	const selectedCordoned = $derived(place?.choices.find((c) => c.name === node)?.cordoned ?? false);
	const anyCordoned = $derived(place?.choices.some((c) => c.cordoned) ?? false);

	function choiceLabel(n: string): string {
		const c = place?.choices.find((x) => x.name === n);
		if (!c) return n;
		const ram = c.freeMb === null ? t('smjestaj.ramNepoznat') : t('smjestaj.slobodno', { n: gb(c.freeMb) });
		const rec = n === place?.recommended ? ` · ${t('smjestaj.preporuka')}` : '';
		const off = c.cordoned ? ` · ${t('smjestaj.iskljucen')}` : '';
		return `${n}${c.edge ? ' (edge)' : ''} · ${ram}${rec}${off}`;
	}

	const steps = [
		{ n: 1, title: 'novi.korak1', desc: 'novi.korak1Opis' },
		{ n: 2, title: 'novi.korak2', desc: 'novi.korak2Opis' },
		{ n: 3, title: 'novi.korak3', desc: 'novi.korak3Opis' },
		{ n: 4, title: 'novi.korak4', desc: 'novi.korak4Opis' }
	];

	onMount(async () => {
		api.nodes().then(
			(ns) => (summaries = Array.isArray(ns) ? ns : null),
			() => (summaries = null)
		);
		// provjera duplog imena prije slanja; kontroler je ionako odbija (SERVICE_EXISTS)
		api.services().then(
			(ss) => {
				existing = Array.isArray(ss) ? ss.map((s) => s.name) : [];
				teams = Array.isArray(ss) ? teamsOf(ss) : [];
			},
			() => (existing = [])
		);
		api.templates().then(
			(ts) => (templates = Array.isArray(ts) ? ts : []),
			(e) => {
				templates = [];
				templatesError = e;
			}
		);
		if (!session.status) await refreshStatus();
	});

	async function choose(id: string) {
		if (source === id) return;
		// ime predloženo iz prethodnog predloška prati novi izbor; ručno upisano ime ostaje
		if (!name || name === source) name = id === CUSTOM ? '' : id;
		source = id;
		detail = null;
		preview = null;
		allowDraft = false;
		if (id === CUSTOM) return;
		try {
			const d = await api.template(id);
			// korisnik je u međuvremenu izabrao drugi predložak: stariji odgovor ne smije prepisati izbor
			if (source !== id) return;
			detail = d;
			expose = d.expose !== null;
		} catch (e) {
			if (source === id) templatesError = e;
		}
	}

	async function runImport() {
		busy = true;
		imported = null;
		importError = null;
		try {
			imported = await api.importCompose(IMPORT_NAME, compose);
			expose = imported.exposedContainer !== null;
		} catch (e) {
			importError = e;
		} finally {
			busy = false;
		}
	}

	function request(): WizardRequest {
		const svc = name.trim();
		return {
			template: source === CUSTOM ? null : source,
			compose: source === CUSTOM ? (imported?.compose ?? null) : null,
			env: source === CUSTOM ? (imported?.env ?? []) : null,
			name: svc,
			node,
			domain,
			expose: exposed ? exposable : null,
			allowDraft,
			team: team.trim() || null
		};
	}

	function toPlacement() {
		if (!node) node = place?.recommended ?? nodes[0] ?? '';
		step = 3;
	}

	async function toReview() {
		if (!message) message = t('novi.porukaZadana', { ime: name.trim() });
		step = 4;
		busy = true;
		preview = null;
		previewError = null;
		try {
			preview = await api.servicePreview(request());
		} catch (e) {
			previewError = e;
		} finally {
			busy = false;
		}
	}

	async function create() {
		busy = true;
		result = null;
		saveError = null;
		recovered = null;
		recoverError = null;
		stopFollow?.();
		followUp = null;
		try {
			result = await api.createService({
				...request(),
				message,
				apply,
				expectedHead: session.status?.head ?? null
			});
			if (result.jobId) stopFollow = pollJob(result.jobId, api.job, (j) => (followUp = j));
			await refreshStatus();
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}

	/** 409 jer se HEAD pomaknuo (ne zauzet servis ili node): ponovno učitavanje stanja pomaže */
	const staleHead = $derived(saveError instanceof ConflictError && saveError.code === null);
	/**
	 * Ishod stvaranja nije poznat (mreža, istek, 5xx): servis je možda stvoren, pa se lozinke mogu preuzeti. Odgovor
	 * 4xx znači da ništa nije commitano.
	 */
	const outcomeUnknown = $derived(
		saveError !== null && !(saveError instanceof ApiError && saveError.status < 500)
	);

	/** odgovor na stvaranje izgubljen (mreža, istek): lozinke se mogu preuzeti još jednom */
	async function recoverCredentials() {
		recoverError = null;
		try {
			recovered = (await api.initialCredentials(name.trim())).credentials;
		} catch (e) {
			recoverError = e;
		}
	}
</script>

{#snippet credentialsPanel(credentials: EnvEntry[])}
	<Panel legend={t('novi.lozinke')}>
		<div class="note">{t('novi.lozinkaJednom')}</div>
		{#each credentials as c (c.key)}
			<div class="att">
				<span></span>
				<code>{c.key}</code>
				<code class="pw">{c.value}</code>
			</div>
		{/each}
	</Panel>
{/snippet}

{#snippet numbered(lines: string[])}
	<ol class="lines">
		{#each lines as line, i (i)}<li><span class="n">{String(i + 1).padStart(2, '0')}</span><span>{line}</span></li>{/each}
	</ol>
{/snippet}

<div class="ph">
	<div>
		<div class="crumb">{t('novi.mrvice')}</div>
		<h1>{t('novi.naslov')}</h1>
	</div>
	<span class="sp"></span>
	<a class="u" href="/">{t('novi.odustani')}</a>
</div>

<div class="wz">
	{#each steps as s (s.n)}
		<div class:on={step === s.n} class:done={step > s.n}><b>{t(s.title)}</b>{t(s.desc)}</div>
	{/each}
</div>

{#if step === 1}
	<div class="tpl">
		{#each templates ?? [] as tp (tp.id)}
			<button
				type="button"
				class="card"
				class:on={source === tp.id}
				disabled={tp.error !== null}
				onclick={() => choose(tp.id)}
			>
				<b>{tp.name}</b>
				<small>{tp.error ?? templateDescription(tp.id, tp.description)}</small>
				<span class="meta">
					{#if tp.status === 'draft'}<Chip variant="drift">{t('katalog.uPripremi')}</Chip>{/if}
					{#if tp.error}<Chip variant="primary">{t('novi.neispravan')}</Chip>{/if}
					{#if tp.minMemoryMb > 0}<small>{t('novi.minRam', { n: tp.minMemoryMb })}</small>{/if}
				</span>
				<span class="lbl">
					{#each tp.containers as c (c.name)}<i
							>{c.name}{c.backup && c.backup !== 'files' && c.backup !== 'none' ? ` (${c.backup})` : ''}</i
						>{/each}
				</span>
			</button>
		{/each}
		<button type="button" class="card" class:on={source === CUSTOM} onclick={() => choose(CUSTOM)}>
			<b>{t('novi.vlastiti')}</b>
			<small>{t('novi.vlastitiOpis')}</small>
			<span class="lbl"><i>{t('novi.bilo')}</i></span>
		</button>
	</div>
	{#if templatesError}
		<div class="note bad gap">
			{t('novi.predlosciGreska', {
				poruka: templatesError instanceof Error ? templatesError.message : String(templatesError)
			})}
		</div>
	{/if}

	{#if source === CUSTOM}
		<div class="gm gap">
			<Panel legend={t('novi.compose')}>
				<p class="mu desc">{t('novi.composeOpis')}</p>
				<textarea class="ed" spellcheck="false" aria-label={t('novi.compose')} bind:value={compose}></textarea>
				<div class="btns row">
					<Btn disabled={busy || !compose.trim()} onclick={runImport}
						>{busy ? t('novi.pregledavam') : t('novi.pregledaj')}</Btn
					>
				</div>
				<SaveFeedback result={null} error={importError} />
			</Panel>
			{#if imported}
				<div class="stack">
					<Panel legend={t('novi.biljeske')}>
						{#if imported.notes.length === 0}
							<p class="mu">{t('novi.bezBiljeski')}</p>
						{:else}
							<ul class="notes">
								{#each imported.notes as n, i (i)}<li>{n}</li>{/each}
							</ul>
						{/if}
					</Panel>
					{#if imported.env.length > 0}
						<Panel legend={t('novi.env')}>
							{#each imported.env as e (e.key)}
								<div class="att">
									<span></span>
									<code>{e.key}</code>
									<span>
										{#if e.secret}<Chip variant="ghost">{t('servis.tajnaSkrivena')}</Chip>{:else}{e.value}{/if}
									</span>
								</div>
							{/each}
						</Panel>
					{/if}
				</div>
				<div class="full">
					<Code title={t('novi.rezultat')} text={imported.compose} />
				</div>
			{/if}
		</div>
	{/if}

	<div class="btns row end">
		{#if source === null}<span class="mu">{t('novi.izaberi')}</span>{/if}
		<Btn variant="primary" disabled={!sourceReady} onclick={() => (step = 2)}>{t('novi.dalje')}</Btn>
	</div>
{:else if step === 2}
	<div class="gm">
		<Panel legend={t('novi.korak2')}>
			<div class="field">
				<label for="nm">{t('novi.ime')}<small>{t('novi.imeOpis')}</small></label>
				<div>
					<input id="nm" type="text" bind:value={name} autocomplete="off" />
					{#if problem === 'format'}
						<div class="err">{t('novi.imeNeispravno')}</div>
					{:else if problem === 'duplicate'}
						<div class="err">{t('novi.imeZauzeto')}</div>
					{/if}
				</div>
			</div>
			<div class="field">
				<label for="tim">{t('novi.tim')}<small>{t('novi.timOpis')}</small></label>
				<div>
					{#if anyTeam}
						<input id="tim" type="text" list="timovi" bind:value={team} autocomplete="off" />
						<datalist id="timovi">
							{#each teams as tm (tm)}<option value={tm}></option>{/each}
						</datalist>
					{:else}
						<select id="tim" bind:value={team}>
							{#each createTeams as tm (tm)}<option value={tm}>{tm}</option>{/each}
						</select>
					{/if}
				</div>
			</div>
			<div class="field">
				<label for="ex">{t('novi.izlozi')}<small>{t('novi.izloziOpis')}</small></label>
				<div>
					<label class="check">
						<input
							id="ex"
							type="checkbox"
							bind:checked={expose}
							disabled={exposable === null || domainRequired}
						/>
						{#if exposable}<code>{exposable.container}:{exposable.port}</code>{/if}
					</label>
					{#if exposable === null}
						<p class="mu hint">{source === CUSTOM ? t('novi.izloziUvoz') : t('novi.izloziNema')}</p>
					{:else if domainRequired}
						<p class="mu hint">{t('novi.izloziObavezno')}</p>
					{/if}
				</div>
			</div>
			{#if exposed}
				<div class="field">
					<label for="sub">{t('novi.poddomena')}<small>{t('novi.poddomenaOpis')}</small></label>
					<div class="inl">
						<input id="sub" type="text" bind:value={subdomain} placeholder={name} autocomplete="off" />
						{#if !(subdomain || name).includes('.')}<span>.{base}</span>{/if}
					</div>
				</div>
				<DnsWarning {domain} />
			{/if}
			<div class="btns row">
				<Btn onclick={() => (step = 1)}>{t('novi.natrag')}</Btn>
				<Btn
					variant="primary"
					disabled={!name.trim() || problem !== null || (exposed && !domain)}
					onclick={toPlacement}>{t('novi.dalje')}</Btn
				>
			</div>
		</Panel>
		<div class="note info">
			{source === CUSTOM
				? t('novi.sazetakVlastiti', { ime: name.trim() || '?' })
				: t('novi.sazetakPredlozak', {
						ime: name.trim() || '?',
						n: chosen?.containers.length ?? 0,
						predlozak: chosen?.name ?? ''
					})}
			{#if detail?.firstRunWarning}<b class="fr">{t('novi.predlozakInstalaterJavan', { domena: domain ?? '…' })}</b>{/if}
		</div>
		{#if source !== CUSTOM && (chosen?.backupHooks ?? []).length > 0}
			<div class="note" data-testid="template-hooks">
				<b>{t('novi.hookovi')}</b>
				<ul>{#each chosen?.backupHooks ?? [] as h (h)}<li><code>{h}</code></li>{/each}</ul>
			</div>
		{/if}
	</div>
{:else if step === 3}
	<Panel legend={t('novi.korak3')}>
		<div class="field">
			<label for="nd">{t('novi.node')}</label>
			<div>
				<select id="nd" bind:value={node}>
					{#each nodes as n (n)}<option value={n}>{choiceLabel(n)}</option>{/each}
				</select>
				{#if selectedCordoned}
					<div class="note place">{t('smjestaj.iskljucenUpozorenje', { node })}</div>
				{:else if anyCordoned}
					<p class="mu hint">{t('smjestaj.iskljucenaPreporuka')}</p>
				{/if}
				{#if selectedEdge}
					<div class="note place">{t('smjestaj.edgeUpozorenje')}</div>
				{:else if place?.edgeExcluded}
					<p class="mu hint">{t('smjestaj.edgeIskljucen', { edge: place.edgeExcluded })}</p>
				{/if}
			</div>
		</div>
		<div class="btns row">
			<Btn onclick={() => (step = 2)}>{t('novi.natrag')}</Btn>
			<Btn variant="primary" disabled={!node || busy} onclick={toReview}>{t('novi.dalje')}</Btn>
		</div>
	</Panel>
{:else}
	{#if busy && !preview && !result}<p class="mu">{t('novi.pregledam')}</p>{/if}
	{#if previewError}
		<div class="stack fb">
			<SaveFeedback result={null} error={previewError} />
			<div class="btns"><Btn onclick={() => (step = 3)}>{t('novi.natrag')}</Btn></div>
		</div>
	{/if}
	{#if preview && !result}
		{#if preview.warnings.length > 0}
			<div class="stack warns">
				{#if blocking.length > 0}
					<div class="note bad" role="alert">
						<b>{t('novi.blokira')}</b>
						<ul>
							{#each blocking as w, i (i)}<li><code>{w.code}</code> {w.message}</li>{/each}
						</ul>
					</div>
				{/if}
				{#each preview.warnings.filter((w) => !blocking.includes(w)) as w, i (i)}
					<div class="note" class:fr={w.code === 'FIRST_RUN_INSTALLER'}><code>{w.code}</code> {w.message}</div>
				{/each}
			</div>
		{/if}
		<div class="g2">
			<div class="stack">
				<Code title="+ services/{name.trim()}/compose.yml" meta={node} text={preview.compose} />
				<Panel legend={t('novi.envKljucevi')}>
					<ul class="keys">
						{#each preview.envKeys as e (e.key)}
							<li><code>{e.key}</code>{#if e.secret}<Chip variant="ghost">{t('novi.tajna')}</Chip>{/if}</li>
						{/each}
					</ul>
				</Panel>
			</div>
			<div class="stack">
				<Code
					title="caddy/Caddyfile"
					meta={preview.caddyDiff ? (domain ?? '') : t('novi.caddyBez')}
					text={preview.caddyDiff}
					diff
				/>
				<Code title={t('novi.backup')}>
					{@render numbered(preview.backupSteps.length > 0 ? preview.backupSteps : [t('novi.bezBackupa')])}
				</Code>
				<Code title={t('novi.instalacija', { node })}>{@render numbered(preview.installSteps)}</Code>
				<Panel legend={t('novi.korak4')}>
					{#if draft}
						<div class="field">
							<span></span>
							<label class="check"
								><input type="checkbox" bind:checked={allowDraft} /> {t('katalog.koristiNacrt')}</label
							>
						</div>
					{/if}
					<div class="field">
						<label for="msg">{t('novi.poruka')}</label>
						<input id="msg" type="text" bind:value={message} />
					</div>
					<div class="field">
						<span></span>
						<label class="check"><input type="checkbox" bind:checked={apply} /> {t('novi.primijeni')}</label>
					</div>
					<div class="btns row">
						<Btn onclick={() => (step = 3)} disabled={busy}>{t('novi.natrag')}</Btn>
						<Btn
							variant="primary"
							disabled={busy || !message.trim() || blocking.length > 0}
							onclick={create}>{busy ? t('servis.spremam') : t('novi.stvori')}</Btn
						>
					</div>
					<div class="stack fb">
						<SaveFeedback result={null} error={saveError} />
						{#if staleHead}
							<Btn onclick={refreshStatus}>{t('servis.ucitajNovo')}</Btn>
						{:else if outcomeUnknown && !recovered}
							<p class="mu">{t('novi.odgovorIzgubljen')}</p>
							<Btn onclick={recoverCredentials}>{t('novi.preuzmiLozinke')}</Btn>
							<SaveFeedback result={null} error={recoverError} />
						{/if}
						{#if recovered}
							{@render credentialsPanel(recovered)}
						{/if}
					</div>
				</Panel>
			</div>
		</div>
	{/if}
	{#if result}
		<div class="gm">
			<div class="stack">
				{#if result.firstRunWarning && result.domain}
					<div class="note bad fr" role="alert">
						<b>{t('novi.predlozakInstalaterJavan', { domena: result.domain })}</b>
						<a class="u" href="https://{result.domain}" target="_blank" rel="noopener">https://{result.domain}</a>
					</div>
				{/if}
				<Panel legend={t('novi.korak4')}>
					<p>
						{result.applied || !apply
							? t('novi.stvoren', { ime: name.trim(), commit: short(result.commit) })
							: t('novi.nijePrimijenjen', { commit: short(result.commit) })}
					</p>
					<SaveFeedback {result} error={null} />
					<h3>{t('novi.nakonInstalacije')}</h3>
					{#if result.jobId}
						{#if followUp}
							<JobSteps steps={followUp.steps} />
							{#if followUp.status === 'running'}
								<p class="mu">{t('novi.posaoTraje')}</p>
							{/if}
						{:else}
							<p class="mu">{t('novi.posaoTraje')}</p>
						{/if}
					{:else}
						<JobSteps
							steps={result.steps.map((s) => ({ name: s.name, status: s.ok ? 'ok' : 'failed', detail: s.detail }))}
						/>
					{/if}
					<div class="btns row">
						<Btn variant="dark" href="/services/{name.trim()}">{t('novi.otvori')}</Btn>
						{#if result.jobId}
							<a class="u" href="/jobs/{result.jobId}">{t('novi.posaoNakon')}</a>
						{/if}
					</div>
				</Panel>
			</div>
			<div class="stack">
				{#if result.credentials.length > 0}
					{@render credentialsPanel(result.credentials)}
				{/if}
				{#if result.notes}
					<Panel legend={t('novi.napomene')}><p class="notes-text">{result.notes}</p></Panel>
				{/if}
			</div>
		</div>
	{/if}
{/if}

<style>
	.tpl {
		display: grid;
		grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
		gap: 22px;
	}

	.tpl .card {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 14px 16px;
		cursor: pointer;
		min-height: 132px;
		display: flex;
		flex-direction: column;
		gap: 4px;
		text-align: start;
		font: inherit;
		color: inherit;
	}

	.tpl .card.on {
		outline: 3px solid var(--or);
		outline-offset: -5px;
	}

	.tpl .card:disabled {
		cursor: not-allowed;
		opacity: 0.6;
	}

	.tpl .card b {
		font: 600 22px/1.1 var(--cond);
	}

	.tpl .card small {
		color: var(--mu);
		font-size: 12px;
	}

	.meta {
		display: flex;
		gap: 6px;
		align-items: center;
		flex-wrap: wrap;
	}

	.lbl {
		display: flex;
		gap: 5px;
		flex-wrap: wrap;
		margin-top: auto;
	}

	.lbl i {
		font-style: normal;
		font-size: 11px;
		border: 1.5px solid var(--ink);
		padding: 1px 6px;
	}

	.gap {
		margin-top: 22px;
	}

	.desc {
		font-size: 12.5px;
		margin: 0 0 10px;
	}

	textarea.ed {
		min-height: 300px;
	}

	.row {
		margin: 16px 0 4px;
	}

	.end {
		justify-content: flex-end;
		align-items: center;
		margin-top: 22px;
	}

	.notes {
		margin-inline-start: 18px;
		font-size: 13px;
		display: grid;
		gap: 4px;
	}

	.full {
		grid-column: 1 / -1;
	}

	.check {
		display: flex;
		gap: 10px;
		align-items: center;
		cursor: pointer;
	}

	.check input {
		width: 16px;
		height: 16px;
		accent-color: var(--ink);
	}

	.fb {
		gap: 14px;
		margin-top: 16px;
	}

	.fb:empty {
		display: none;
	}

	.place {
		margin-top: 8px;
	}

	.hint {
		font-size: 12px;
		margin-top: 6px;
	}

	.warns {
		margin-bottom: 20px;
		gap: 10px;
	}

	.fr {
		font-weight: 600;
	}

	b.fr {
		display: block;
		margin-top: 8px;
	}

	.pw {
		user-select: all;
		word-break: break-all;
	}

	.notes-text {
		font-size: 13px;
		white-space: pre-wrap;
	}

	.keys {
		list-style: none;
		display: grid;
		grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
		gap: 6px 16px;
		font-size: 12.5px;
	}

	.keys li {
		display: flex;
		gap: 8px;
		align-items: center;
		padding: 4px 0;
		border-bottom: 1px dashed var(--soft);
	}

	.lines {
		list-style: none;
		padding: 10px 14px;
	}

	.lines li {
		display: grid;
		grid-template-columns: 3ch 1fr;
		gap: 1ch;
		word-break: break-word;
	}

	.lines .n {
		color: var(--scrmu);
	}

	h3 {
		font: 600 18px/1.1 var(--cond);
		margin: 14px 0 6px;
	}
</style>
