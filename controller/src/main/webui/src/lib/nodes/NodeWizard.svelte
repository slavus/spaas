<script lang="ts">
	import { profileDescription } from '../builtinText.ts';
	import { onMount } from 'svelte';
	import {
		api,
		type AddNodeRequest,
		type CodedWarning,
		type JobSnapshot,
		type NodeMode,
		type NodeProbe,
		type ProfileInfo
	} from '../api';
	import { pollJob } from '../adopt';
	import { codeText } from '../errorInfo';
	import { t } from '../i18n/t';
	import SaveFeedback from '../SaveFeedback.svelte';
	import { refreshStatus, session } from '../session.svelte';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Code from '../ui/Code.svelte';
	import JobSteps from '../ui/JobSteps.svelte';
	import { AUTO_PROFILES, labelChips, parseLabels, profileBody } from './nodes';
	import ProfileOrder from './ProfileOrder.svelte';

	/**
	 * Čarobnjak „Dodaj node“ (spec 13): 1. pristup i otisak host ključa, 2. profili uz pregled generirane skripte (samo
	 * novi server), 3. pokretanje posla s koracima. Lozinka je samo u polju i u zahtjevu pripreme: briše se iz stanja čim
	 * je zahtjev poslan i nikad se ne prikazuje.
	 */
	type Mode = 'provision' | 'existing';
	type Access = 'password' | 'key';

	let step = $state(1);
	let mode = $state<Mode>('provision');
	let access = $state<Access>('password');
	let name = $state('');
	let address = $state('');
	let port = $state(22);
	let user = $state('root');
	let labels = $state('');
	// zadana bazna putanja klastera (nova instalacija /apps, stariji klaster /services)
	let basePath = $state(session.status?.basePath ?? '/apps');
	let password = $state('');
	/** način rada novog noda; postojeći server ga dobiva naknadno na nodeu (treba mu wg IP) */
	let nodeMode = $state<NodeMode>('ssh');
	let warnings = $state<CodedWarning[]>([]);

	let fingerprint = $state('');
	let confirmed = $state(false);
	let probe = $state<NodeProbe | null>(null);
	let busy = $state(false);
	let error = $state<unknown>(null);
	let controlKey = $state<string | null>(null);

	let profiles = $state<ProfileInfo[]>([]);
	let selected = $state<string[]>([]);
	let extra = $state('');
	let hook = $state('');
	let script = $state<string | null>(null);
	let scriptError = $state<unknown>(null);

	let jobId = $state<string | null>(null);
	let job = $state<JobSnapshot | null>(null);
	let passwordSent = $state(false);

	const NAME = /^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$/;
	const nameOk = $derived(NAME.test(name.trim()));
	const family = $derived(probe?.family ?? null);
	/** novi server s ključem ili postojeći: prijava ključem kontrolera daje distribuciju i hardver */
	const identifies = $derived(mode === 'existing' || access === 'key');
	const canNext = $derived(
		nameOk &&
			address.trim() !== '' &&
			fingerprint !== '' &&
			confirmed &&
			!busy &&
			(mode === 'existing' || access === 'key' || password !== '') &&
			probe?.supported !== false &&
			(!identifies || probe?.access === true) &&
			basePath.trim().startsWith('/')
	);
	const steps = $derived([
		{ n: 1, title: 'noviNode.korak1', desc: 'noviNode.korak1Opis' },
		{ n: 2, title: 'noviNode.korak2', desc: mode === 'existing' ? 'noviNode.profilNovi' : 'noviNode.korak2Opis' },
		{ n: 3, title: 'noviNode.korak3', desc: 'noviNode.korak3Opis' }
	]);

	onMount(() => {
		api.profiles().then(
			(p) => (profiles = p),
			(e) => (scriptError = e)
		);
	});

	// javni ključ kontrolera za ručni upis na node (pristup „ključ je već na nodeu“)
	$effect(() => {
		if (access !== 'key' || controlKey !== null) return;
		controlKey = '';
		api.clusterKey('spaas-control').then(
			(k) => (controlKey = k.key),
			() => (controlKey = '')
		);
	});

	function resetProbe() {
		fingerprint = '';
		confirmed = false;
		probe = null;
	}

	async function probeKey() {
		busy = true;
		error = null;
		resetProbe();
		try {
			fingerprint = (await api.probeNode(address.trim(), port)).fingerprint;
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	/** Uz potvrđen otisak: prijava ključem kontrolera (strogo prema otisku) za distribuciju i hardver. */
	async function onConfirm() {
		probe = null;
		reconfirm = false;
		if (!confirmed || !identifies) return;
		busy = true;
		error = null;
		try {
			probe = await api.probeNode(address.trim(), port, fingerprint, basePath.trim());
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	function next() {
		error = null;
		step = mode === 'existing' ? 3 : 2;
	}

	function back() {
		error = null;
		step = step === 3 && mode === 'existing' ? 1 : step - 1;
	}

	/** redoslijed spajanja je redoslijed odabira (mijenja se strelicama); kasniji nadjačava */
	function toggle(p: string, on: boolean) {
		selected = on ? [...selected.filter((x) => x !== p), p] : selected.filter((x) => x !== p);
	}

	/** Promjena načina ili pristupa mijenja i provjeru: otisak treba ponovno potvrditi (i ponoviti prijavu ključem). */
	let reconfirm = $state(false);
	function accessChanged() {
		if (confirmed) reconfirm = true;
		confirmed = false;
		probe = null;
		error = null;
	}

	const previewReq = $derived({
		name: name.trim(),
		...profileBody(selected, extra, hook),
		family,
		port,
		basePath: basePath.trim()
	});
	/** skripta je za trenutni izbor (inače pregled još nije osvježen i Dalje čeka) */
	let scriptFor = $state('');
	const scriptCurrent = $derived(script !== null && scriptFor === JSON.stringify(previewReq));

	let seq = 0;
	$effect(() => {
		if (step !== 2) return;
		const req = previewReq;
		const key = JSON.stringify(req);
		const mine = ++seq;
		const timer = setTimeout(() => {
			api.previewScript(req).then(
				(r) => {
					if (mine === seq) {
						script = r.script;
						scriptFor = key;
						scriptError = null;
					}
				},
				(e) => {
					if (mine === seq) scriptError = e;
				}
			);
		}, 250);
		return () => clearTimeout(timer);
	});

	function request(): AddNodeRequest {
		const body = profileBody(selected, extra, hook);
		const req: AddNodeRequest = {
			name: name.trim(),
			address: address.trim(),
			port,
			user: mode === 'existing' ? user.trim() || 'root' : 'root',
			hostKey: fingerprint,
			basePath: basePath.trim(),
			labels: Object.keys(parseLabels(labels)).length ? parseLabels(labels) : null
		};
		if (mode === 'provision') {
			req.mode = 'provision';
			req.password = access === 'password' ? password : null;
			req.profiles = body.profiles;
			req.extraPackages = body.extraPackages;
			req.hook = body.hook;
			req.nodeMode = nodeMode;
		}
		return req;
	}

	let stop = () => {};
	$effect(() => () => stop());

	async function start() {
		busy = true;
		error = null;
		const req = request();
		// tijelo je serijalizirano pri pozivu; lozinka odmah nestaje iz stanja i objekta zahtjeva
		const pending = api.addNode(req);
		passwordSent = req.password != null && req.password !== '';
		password = '';
		req.password = null;
		try {
			const r = await pending;
			warnings = r.warnings ?? [];
			jobId = r.jobId;
			stop = pollJob(r.jobId, api.job, (j) => (job = j));
			// zaglavlje (popis nodeova); neuspjelo osvježavanje ne smije sakriti posao
			refreshStatus().catch(() => {});
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}
</script>

<div class="wz">
	{#each steps as s (s.n)}
		<div class:on={step === s.n} class:done={step > s.n} class:skip={s.n === 2 && mode === 'existing'}>
			<b>{t(s.title)}</b>{t(s.desc)}
		</div>
	{/each}
</div>

<div class="sh">
	<div class="body">
		{#if step === 1}
			<div class="gm">
				<div>
					<div class="field">
						<span class="flabel">{t('noviNode.nacin')}</span>
						<div class="radio" role="radiogroup" aria-label={t('noviNode.nacin')}>
							<label><input type="radio" name="nw-mode" value="provision" bind:group={mode} onchange={accessChanged} />{t('noviNode.nacinNovi')}</label>
							<label><input type="radio" name="nw-mode" value="existing" bind:group={mode} onchange={accessChanged} />{t('noviNode.nacinPostojeci')}</label>
						</div>
					</div>
					<div class="field">
						<label for="nw-name">{t('noviNode.ime')}<small>{t('noviNode.imeOpis')}</small></label>
						<input id="nw-name" type="text" autocomplete="off" spellcheck="false" bind:value={name} />
					</div>
					<div class="field">
						<label for="nw-addr">{t('noviNode.adresa')}</label>
						<div class="addr">
							<input
								id="nw-addr"
								type="text"
								autocomplete="off"
								spellcheck="false"
								placeholder="203.0.113.25"
								bind:value={address}
								oninput={resetProbe}
							/>
							<label for="nw-port" class="sr">{t('noviNode.port')}</label>
							<span class="colon">:</span>
							<input id="nw-port" type="number" min="1" max="65535" bind:value={port} oninput={resetProbe} />
						</div>
					</div>
					{#if mode === 'existing'}
						<div class="field">
							<label for="nw-user">{t('noviNode.korisnik')}</label>
							<input id="nw-user" type="text" autocomplete="off" bind:value={user} />
						</div>
					{:else}
						<div class="field">
							<span class="flabel">{t('noviNode.korisnik')}<small>{t('noviNode.korisnikRootOpis')}</small></span>
							<code class="ro">{t('noviNode.korisnikRoot')}</code>
						</div>
						<div class="field">
							<span class="flabel">{t('noviNode.pristup')}</span>
							<div class="radio" role="radiogroup" aria-label={t('noviNode.pristup')}>
								<label><input type="radio" name="nw-access" value="password" bind:group={access} onchange={accessChanged} />{t('noviNode.pristupLozinka')}</label>
								<label><input type="radio" name="nw-access" value="key" bind:group={access} onchange={accessChanged} />{t('noviNode.pristupKljuc')}</label>
							</div>
						</div>
						{#if access === 'password'}
							<div class="field">
								<label for="nw-pw">{t('noviNode.lozinka')}<small>{t('noviNode.lozinkaOpis')}</small></label>
								<input id="nw-pw" type="password" autocomplete="off" spellcheck="false" bind:value={password} />
							</div>
						{:else}
							<div class="field">
								<span class="flabel">{t('noviNode.kljucKontrolera')}<small>{t('noviNode.kljucKontroleraOpis')}</small></span>
								<code class="ro key">{controlKey || '…'}</code>
							</div>
						{/if}
					{/if}
					{#if mode === 'provision'}
						<div class="field">
							<span class="flabel">{t('nacinRada.naslov')}<small>{t('nacinRada.opisCarobnjak')}</small></span>
							<div class="radio" role="radiogroup" aria-label={t('nacinRada.naslov')}>
								<label><input type="radio" name="nw-node-mode" value="ssh" bind:group={nodeMode} />{t('nacinRada.ssh')}</label>
								<label><input type="radio" name="nw-node-mode" value="agent" bind:group={nodeMode} />{t('nacinRada.agent')}</label>
							</div>
						</div>
					{:else}
						<p class="mu small">{t('nacinRada.postojeci')}</p>
					{/if}
					<div class="field">
						<label for="nw-labels">{t('noviNode.oznake')}<small>{t('noviNode.oznakeOpis')}</small></label>
						<input id="nw-labels" type="text" autocomplete="off" spellcheck="false" bind:value={labels} />
					</div>
					<div class="field">
						<label for="nw-base">{t('noviNode.putanja')}<small>{t('noviNode.putanjaOpis')}</small></label>
						<input id="nw-base" type="text" autocomplete="off" spellcheck="false" bind:value={basePath} />
					</div>

					<div class="btns probe">
						<Btn variant="dark" disabled={busy || !nameOk || !address.trim()} onclick={probeKey}
							>{busy && !fingerprint ? t('noviNode.provjeravam') : t('noviNode.provjeri')}</Btn
						>
						{#if labels.trim()}
							<span class="chips">{#each labelChips(parseLabels(labels)) as l (l)}<Chip variant="ghost">{l}</Chip>{/each}</span>
						{/if}
					</div>

					{#if fingerprint}
						<div class="fpbox">
							<p class="mu small">{t('noviNode.otisakOpis')}</p>
							<pre class="cmd">{t('noviNode.otisakNaredba')}</pre>
							<div class="fp">
								<small>{t('noviNode.otisak')} · {address.trim()}:{port}</small>
								<code>{fingerprint}</code>
							</div>
							<label class="confirm">
								<input type="checkbox" bind:checked={confirmed} onchange={onConfirm} />
								<span>{t('noviNode.otisakOdgovara')}</span>
							</label>
							{#if confirmed && identifies}
								{#if busy}
									<p class="mu small">{t('noviNode.prepoznajem')}</p>
								{:else if probe && probe.access === false}
									<div class="note bad" role="alert">{t('noviNode.bezPristupa', { poruka: probe.accessError ?? '' })}</div>
								{:else if probe && probe.supported === false}
									<div class="note bad" role="alert">{t('noviNode.nepodrzano', { poruka: probe.message ?? probe.os ?? '' })}</div>
								{:else if probe}
									<p class="ok-line">
										{t('noviNode.prepoznato', {
											os: probe.os ?? '?',
											verzija: probe.version ?? '',
											obitelj: probe.family ?? '?',
											jezgre: probe.cpu ?? '?',
											ram: probe.memMb ? Math.round(probe.memMb / 1024) : '?',
											disk: probe.diskGb ?? '?'
										})}
									</p>
								{/if}
							{:else if confirmed}
								<p class="mu small">{t('noviNode.lozinkomKasnije')}</p>
							{/if}
							{#if !confirmed && reconfirm}<div class="note" role="status">{t('noviNode.ponovnoPotvrdi')}</div>{/if}
							{#if !confirmed}<div class="note">{t('noviNode.otisakUpozorenje')}</div>{/if}
						</div>
					{/if}
					<SaveFeedback result={null} {error} />
				</div>
				<div class="note info">{mode === 'existing' ? t('noviNode.postojeciInfo') : t('noviNode.pristupInfo')}</div>
			</div>
			<div class="btns end">
				<Btn variant="primary" disabled={!canNext} onclick={next}>{t('noviNode.dalje')}</Btn>
			</div>
		{:else if step === 2}
			<div class="gm prof">
				<div>
					<h3 class="s">{t('noviNode.profili')} <span class="mu">({t('noviNode.profiliOpis')})</span></h3>
					{#each profiles as p (p.name)}
						{@const locked = AUTO_PROFILES.includes(p.name)}
						<label class="chk" class:locked>
							<input
								type="checkbox"
								checked={p.name === 'base' || selected.includes(p.name)}
								disabled={locked}
								onchange={(e) => toggle(p.name, e.currentTarget.checked)}
							/>
							<span><b>{p.name}</b> <span class="mu">{profileDescription(p.name, p.description)}</span></span>
							<span class="mu tag"
								>{p.name === 'base' ? t('noviNode.obavezan') : p.name === 'edge' ? t('noviNode.samEdge') : ''}</span
							>
						</label>
					{/each}
					<ProfileOrder {selected} onchange={(l) => (selected = l)} />
					<div class="field top">
						<label for="nw-extra">{t('noviNode.dodatniPaketi')}<small>{t('noviNode.dodatniPaketiOpis')}</small></label>
						<input id="nw-extra" type="text" spellcheck="false" placeholder={t('noviNode.dodatniPaketiPrimjer')} bind:value={extra} />
					</div>
					<div class="field">
						<label for="nw-hook">{t('noviNode.hook')}<small>{t('noviNode.hookOpis')}</small></label>
						<input id="nw-hook" type="text" spellcheck="false" placeholder={t('noviNode.hookPrimjer')} bind:value={hook} />
					</div>
					<SaveFeedback result={null} error={scriptError} />
				</div>
				<div>
					<Code title={t('noviNode.skripta', { ime: name.trim() })} meta={family ?? '?'}>
						<pre class="script">{script ?? t('noviNode.skriptaRacunam')}</pre>
					</Code>
					{#if !family}<p class="mu small fam">{t('noviNode.obiteljNepoznata')}</p>{/if}
				</div>
			</div>
			<div class="btns between">
				<Btn onclick={back}>{t('noviNode.natrag')}</Btn>
				<Btn variant="primary" disabled={!scriptCurrent} onclick={() => (step = 3)}>{t('noviNode.dalje')}</Btn>
			</div>
		{:else}
			<div class="gm">
				<div>
					{#if !jobId}
						<h3 class="s">{t('noviNode.sazetak')}</h3>
						<dl class="dl2">
							<dt>{t('noviNode.ime')}</dt>
							<dd><b>{name.trim()}</b></dd>
							<dt>{t('noviNode.adresa')}</dt>
							<dd>{mode === 'existing' ? user.trim() || 'root' : 'root'}@{address.trim()}:{port}</dd>
							<dt>{t('noviNode.otisak')}</dt>
							<dd><code>{fingerprint}</code></dd>
							<dt>{t('noviNode.putanja')}</dt>
							<dd>{basePath.trim()}</dd>
							{#if labels.trim()}
								<dt>{t('noviNode.oznake')}</dt>
								<dd class="chips">{#each labelChips(parseLabels(labels)) as l (l)}<Chip variant="ghost">{l}</Chip>{/each}</dd>
							{/if}
							{#if mode === 'provision'}
								<dt>{t('noviNode.profili')}</dt>
								<dd class="chips">
									<Chip variant="dark">base</Chip>{#each selected as p (p)}<Chip>{p}</Chip>{/each}
								</dd>
								{#if extra.trim()}
									<dt>{t('noviNode.dodatniPaketi')}</dt>
									<dd>{profileBody([], extra, '').extraPackages.join(', ')}</dd>
								{/if}
								{#if hook.trim()}
									<dt>{t('noviNode.hook')}</dt>
									<dd><code>{hook.trim()}</code></dd>
								{/if}
								<dt>{t('noviNode.pristup')}</dt>
								<dd>{access === 'password' ? t('noviNode.pristupLozinka') : t('noviNode.pristupKljuc')}</dd>
								<dt>{t('nacinRada.naslov')}</dt>
								<dd>
									{t(`nacinRada.${nodeMode}`)}
									{#if nodeMode === 'agent'}<div class="mu small">{t('nacinRada.pregledAgent')}</div>{/if}
								</dd>
							{/if}
						</dl>
						<SaveFeedback result={null} {error} />
						<div class="btns between">
							<Btn onclick={back} disabled={busy}>{t('noviNode.natrag')}</Btn>
							<Btn variant="primary" disabled={busy || (mode === 'provision' && access === 'password' && password === '')} onclick={start}
								>{busy ? t('noviNode.pokrecem') : mode === 'provision' ? t('noviNode.pripremi') : t('noviNode.dodajPostojeci')}</Btn
							>
						</div>
					{:else}
						<h3 class="s">
							{job?.title ?? t('posao.pokrenut', { id: jobId })}
							{#if job}<span class="mu">· {t(`posao.stanje.${job.status}`)}</span>{/if}
						</h3>
						{#if warnings.length}
							<div class="note gap-b" role="status">
								{t('nacinRada.upozorenjaPriprema')}
								<ul>{#each warnings as w, i (i)}<li>{codeText(w.code) ?? w.message}</li>{/each}</ul>
							</div>
						{/if}
						{#if job}<JobSteps steps={job.steps} />{/if}
						{#if passwordSent}<p class="mu small pwgone">{t('noviNode.lozinkaObrisana')}</p>{/if}
						<SaveFeedback result={null} {error} />
						<div class="btns between">
							<a class="u" href="/jobs/{jobId}">{t('posao.otvori')}</a>
							{#if job && job.status !== 'running'}
								<span class="btns">
									<Btn href="/nodes">{t('noviNode.naPopis')}</Btn>
									{#if job.status === 'ok'}<Btn variant="dark" href="/nodes/{name.trim()}">{t('noviNode.otvoriNode')}</Btn>{/if}
								</span>
							{/if}
						</div>
					{/if}
				</div>
				<div class="note info">{mode === 'existing' ? t('noviNode.postojeciInfo') : t('noviNode.pristupInfo')}</div>
			</div>
		{/if}
	</div>
</div>

<style>
	.body {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px;
	}

	.wz div.skip {
		text-decoration: line-through;
		text-decoration-color: var(--soft);
	}

	.flabel {
		font-weight: 700;
	}

	.flabel small {
		display: block;
		font-weight: 400;
		color: var(--mu);
		font-size: 11.5px;
	}

	.addr {
		display: grid;
		grid-template-columns: 1fr auto 90px;
		align-items: center;
	}

	.colon {
		padding: 0 6px;
		color: var(--mu);
	}

	.sr {
		position: absolute;
		width: 1px;
		height: 1px;
		overflow: hidden;
		clip: rect(0 0 0 0);
	}

	.ro {
		align-self: center;
		justify-self: start;
	}

	.ro.key {
		font-size: 11.5px;
		word-break: break-all;
		padding: 6px 8px;
	}

	.probe {
		margin-top: 6px;
		align-items: center;
	}

	.chips {
		display: flex;
		gap: 6px;
		flex-wrap: wrap;
	}

	.fpbox {
		margin-top: 18px;
		border-top: 1px dashed var(--soft);
		padding-top: 14px;
	}

	.small {
		font-size: 12.5px;
	}

	.cmd {
		background: var(--scr);
		color: var(--scrtx);
		font: 12.5px/1.6 var(--mono);
		padding: 8px 12px;
		margin: 6px 0 14px;
		border: 2px solid var(--ink);
		overflow: auto;
	}

	.fp {
		border: 2px solid var(--ink);
		background: #fff;
		padding: 12px 14px;
		display: grid;
		gap: 4px;
	}

	.fp small {
		color: var(--mu);
		font-size: 11.5px;
	}

	.fp code {
		font-size: 15px;
		font-weight: 700;
		word-break: break-all;
		background: none;
		padding: 0;
	}

	.confirm {
		display: flex;
		gap: 10px;
		align-items: center;
		margin: 14px 0 10px;
		font-weight: 700;
		cursor: pointer;
	}

	.confirm input {
		width: 18px;
		height: 18px;
		accent-color: var(--ink);
	}

	.ok-line {
		font-size: 12.5px;
		border-inline-start: 3px solid var(--ok);
		padding: 4px 10px;
		background: #eef8f3;
	}

	.btns.end {
		margin-top: 22px;
		justify-content: flex-end;
	}

	.btns.between {
		margin-top: 22px;
		justify-content: space-between;
		align-items: center;
	}

	.prof {
		grid-template-columns: 1fr 480px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 10px;
	}

	h3.s .mu {
		font-weight: 400;
	}

	.chk {
		display: grid;
		grid-template-columns: 22px 1fr auto;
		gap: 8px;
		align-items: center;
		padding: 8px 0;
		border-bottom: 1px dashed var(--soft);
		font-size: 13px;
		cursor: pointer;
	}

	.chk input {
		width: 16px;
		height: 16px;
		accent-color: var(--ink);
	}

	.chk b {
		font-weight: 500;
	}

	.chk.locked {
		cursor: default;
	}

	.tag {
		font-size: 11.5px;
	}

	.top {
		margin-top: 16px;
	}

	.script {
		font: inherit;
		padding: 10px 14px;
		overflow: auto;
		white-space: pre;
		max-height: 520px;
	}

	.dl2 {
		display: grid;
		grid-template-columns: 170px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
		margin-bottom: 8px;
	}

	.dl2 dt {
		color: var(--mu);
	}

	.fam {
		margin-top: 8px;
	}

	.pwgone {
		margin-top: 10px;
	}

	.gap-b {
		margin-bottom: 14px;
	}

	.gap-b ul {
		margin-block: 6px 0;
		padding-inline-start: 18px;
	}
</style>
