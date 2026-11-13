<script lang="ts">
	import { onDestroy } from 'svelte';
	import { viewingAs } from '#lib/access.ts';
	import { pollJob } from '#lib/adopt.ts';
	import {
		api,
		describe,
		type JobSnapshot,
		type SecretFile,
		type SecretRecipient,
		type SecretsOverview
	} from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import JobSteps from '#lib/ui/JobSteps.svelte';
	import { portal } from '#lib/ui/portal.ts';
	import { focusTrap } from '#lib/ui/focusTrap.ts';

	/**
	 * Tajne klastera (mockup `setSecrets`): stalni retci za ključeve koji nisu u gitu i po redak za svaku .age datoteku.
	 * Vrijednosti se nikad ne prikazuju, samo putanja, za koliko je primatelja šifrirano i gdje se koristi.
	 * Recovery ključ (samo javni age1…) se dodaje i uklanja uz ponovno šifriranje svega u jednom commitu; rotacija
	 * ključa klastera je posao s koracima i traži upis imena klastera. „Prikaži kao“ je samo pregled.
	 */
	let data = $state<SecretsOverview | null>(null);
	let error = $state<string | null>(null);

	const readonly = $derived(viewingAs(session.me));

	// dodavanje recovery ključa
	let addOpen = $state(false);
	let label = $state('');
	let recipient = $state('');
	let busy = $state(false);
	let formError = $state<string | null>(null);
	/** ishod zadnjeg ponovnog šifriranja (dodano ili uklonjeno) s commitom */
	let done = $state<{ text: string; commit: string; skipped: string[] } | null>(null);

	// uklanjanje
	let removing = $state<SecretRecipient | null>(null);

	// rotacija
	let rotateOpen = $state(false);
	let job = $state<JobSnapshot | null>(null);
	let stopPoll: (() => void) | null = null;

	onDestroy(() => stopPoll?.());

	/** rotacija traje (i dok se posao koji je već tekao još nije učitao): izmjene primatelja čekaju */
	const rotating = $derived(job ? job.status === 'running' : !!data?.rotationJob);
	const recoveryCount = $derived(data?.recipients.filter((r) => r.kind === 'RECOVERY').length ?? 0);

	function openAdd() {
		label = '';
		recipient = '';
		formError = null;
		addOpen = true;
	}

	function closeAdd() {
		if (!busy) addOpen = false;
	}

	async function submitAdd() {
		formError = null;
		if (!label.trim() || !recipient.trim()) {
			formError = t('tajne.obavezno');
			return;
		}
		busy = true;
		try {
			const r = await api.addRecoveryKey(label.trim(), recipient.trim());
			done = { text: t('tajne.dodano'), commit: r.commit, skipped: r.skipped ?? [] };
			addOpen = false;
			await load();
		} catch (e) {
			formError = describe(e);
		} finally {
			busy = false;
		}
	}

	async function confirmRemove() {
		const r = removing;
		removing = null;
		if (!r) return;
		error = null;
		busy = true;
		try {
			const res = await api.removeRecoveryKey(r.recipient);
			done = { text: t('tajne.uklonjeno'), commit: res.commit, skipped: res.skipped ?? [] };
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	/** Prati posao rotacije (pokrenut ovdje ili, nakon povratka na stranicu, onaj koji već traje). */
	function follow(jobId: string) {
		stopPoll?.();
		stopPoll = pollJob(
			jobId,
			api.job,
			(j) => {
				job = j;
				if (j.status !== 'running') void load();
			},
			1500,
			(e) => (error = describe(e))
		);
	}

	async function confirmRotate(typed: string) {
		rotateOpen = false;
		error = null;
		done = null;
		try {
			follow((await api.rotateClusterKey(typed)).jobId);
		} catch (e) {
			error = describe(e);
		}
	}

	/** ključevi izvan gita (ili samo javni u gitu); tekstovi su u `tajne.stalno.<ključ>.*` */
	const FIXED = ['kljucKlastera', 'wireguard', 'spaasControl', 'hostKljucevi'] as const;

	$effect(() => {
		load();
	});

	async function load() {
		try {
			data = await api.secrets();
			// rotacija pokrenuta prije (druga kartica, povratak na stranicu): prati se i gumbi su onemogućeni
			if (data.rotationJob && job?.id !== data.rotationJob) follow(data.rotationJob);
		} catch (e) {
			error = describe(e);
		}
	}

	function stale(f: SecretFile): boolean {
		return f.stanzas !== f.expected || !f.decryptable || f.current === false;
	}

	function short(commit: string): string {
		return commit.slice(0, 7);
	}

	function abbrev(recipient: string): string {
		return recipient.length > 16 ? `${recipient.slice(0, 8)}…${recipient.slice(-4)}` : recipient;
	}

	/** prijevod koda s rezervom za kod koji GUI još ne poznaje */
	function tr(prefix: string, code: string, fallback: string): string {
		const key = `${prefix}.${code}`;
		const text = t(key);
		return text === key ? t(`${prefix}.${fallback}`) : text;
	}

	const staleCount = $derived(data?.files.filter(stale).length ?? 0);
</script>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{/if}

<table class="tight mb" data-testid="secrets-table">
	<thead>
		<tr>
			<th>{t('tajne.tajna')}</th>
			<th>{t('tajne.git')}</th>
			<th>{t('tajne.sifrirano')}</th>
			<th>{t('tajne.gdje')}</th>
			<th>{t('tajne.rotacija')}</th>
		</tr>
	</thead>
	<tbody>
		{#each FIXED as k (k)}
			<tr>
				<td><b>{t(`tajne.stalno.${k}.naziv`)}</b></td>
				<td class="mu sm">{t(`tajne.stalno.${k}.git`)}</td>
				<td class="mu">-</td>
				<td class="mu sm">{t(`tajne.stalno.${k}.gdje`)}</td>
				<td class="mu sm">{t(`tajne.stalno.${k}.rotacija`)}</td>
			</tr>
		{/each}
		{#if data}
			{#each data.files as f (f.path)}
				<tr class:drift={stale(f)} data-testid="secret-row">
					<td><b>{tr('tajne.vrsta', f.kind, 'other')}</b></td>
					<td class="mu sm path">{f.path}</td>
					<td class="enc">
						{t('tajne.primatelja', { n: f.stanzas, od: f.expected })}
						{#if f.stanzas !== f.expected || f.current === false}
							<Chip variant="drift">{t('tajne.ponovnoSifrirati')}</Chip>
						{/if}
						{#if !f.decryptable}
							<Chip variant="drift">{t('tajne.neDesifrira')}</Chip>
						{/if}
					</td>
					<td class="mu sm">{tr('tajne.koristi', f.usedWhere, 'unknown')}</td>
					<td class="mu sm">{tr('tajne.rotacijaVrsta', f.kind, 'other')}</td>
				</tr>
			{:else}
				<tr><td colspan="5" class="mu">{t('tajne.nema')}</td></tr>
			{/each}
		{/if}
	</tbody>
</table>

{#if data?.recipientsState}
	<div
		class="note stale {data.recipientsState === 'CURRENT' ? 'ok' : data.recipientsState === 'STALE' ? 'warn' : 'info'}"
		data-testid="recipients-state"
	>
		{t(`tajne.stanjePrimatelja.${data.recipientsState}`)}
	</div>
{/if}
{#if staleCount > 0}
	<div class="note info stale" role="status">{t('tajne.zastarjelo', { n: staleCount })}</div>
{/if}

<div class="g2">
	<div>
		<h3 class="s">{t('tajne.primatelji')}</h3>
		{#if data}
			<table class="tight" data-testid="recipients">
				<tbody>
					{#each data.recipients as r (r.recipient)}
						<tr data-testid="recipient-row">
							<td>{r.kind === 'CLUSTER' ? t('tajne.klaster') : t('tajne.recovery', { oznaka: r.label })}</td>
							<td class="mu key" title={r.recipient}>{abbrev(r.recipient)}</td>
							<td class="mu">{r.kind === 'CLUSTER' ? t('tajne.kontroler') : t('tajne.recoveryOpis')}</td>
							<td class="act">
								{#if r.kind === 'RECOVERY'}
									<Btn disabled={readonly || busy || rotating} onclick={() => (removing = r)}
										>{t('tajne.ukloni')}</Btn
									>
								{/if}
							</td>
						</tr>
					{:else}
						<tr><td class="mu">{t('tajne.nemaPrimatelja')}</td></tr>
					{/each}
				</tbody>
			</table>
			<div class="btns">
				<Btn variant="primary" disabled={readonly || busy || rotating} onclick={openAdd}
					>{t('tajne.dodajRecovery')}</Btn
				>
				<Btn
					variant="danger"
					disabled={readonly || busy || rotating || !data.cluster}
					onclick={() => (rotateOpen = true)}>{t('tajne.rotiraj')}</Btn
				>
			</div>
		{/if}
	</div>
	<div>
		<div class="note info"><b>{t('tajne.oporavakNaslov')}</b> {t('tajne.oporavak')}</div>
		<div class="note info hist">{t('tajne.povijestNapomena')}</div>
	</div>
</div>

{#if done}
	<div class="note ok res" role="status" data-testid="reencrypted">
		{done.text}
		{t('tajne.commit')} <a href="/history?commit={done.commit}"><code>{short(done.commit)}</code></a>
	</div>
	{#if done.skipped.length > 0}
		<div class="note warn res" data-testid="reencrypt-skipped">
			{t('tajne.preskoceno', { datoteke: done.skipped.join(', ') })}
		</div>
	{/if}
{/if}

{#if job}
	<div class="job" data-testid="rotation-job">
		<h3 class="s">{t('tajne.rotacijaPosao')}</h3>
		<JobSteps steps={job.steps} />
		{#if job.status === 'ok'}
			<div class="note ok" role="status">{t('tajne.posaoGotov')}</div>
		{:else if job.status !== 'running'}
			<div class="note bad" role="alert">{t('tajne.posaoNijeUspio')}</div>
		{/if}
		<a href="/jobs/{job.id}">{job.id}</a>
	</div>
{/if}

<Confirm
	open={removing !== null}
	message={removing
		? `${t('tajne.ukloniPotvrda', { oznaka: removing.label })}${recoveryCount <= 1 ? ` ${t('tajne.ukloniZadnji')}` : ''}`
		: ''}
	confirmLabel={t('tajne.ukloniDa')}
	onconfirm={confirmRemove}
	oncancel={() => (removing = null)}
/>

<Confirm
	open={rotateOpen}
	message={`${t('tajne.rotirajPotvrda')} ${t('tajne.povijestNapomena')}`}
	confirmLabel={t('tajne.rotirajDa')}
	typeToConfirm={data?.cluster ?? null}
	onconfirm={confirmRotate}
	oncancel={() => (rotateOpen = false)}
/>

<svelte:window
	onkeydown={(e) => {
		if (addOpen && e.key === 'Escape') closeAdd();
	}}
/>

{#if addOpen}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="add-title" use:focusTrap>
				<h2 id="add-title">{t('tajne.dodajNaslov')}</h2>
				<label class="f">
					<span>{t('tajne.oznaka')}</span>
					<input type="text" maxlength="64" placeholder={t('tajne.oznakaPrimjer')} data-autofocus bind:value={label} />
				</label>
				<label class="f">
					<span>{t('tajne.primatelj')}</span>
					<input type="text" autocomplete="off" spellcheck="false" placeholder="age1…" bind:value={recipient} />
				</label>
				<p class="mu sm">{t('tajne.primateljPomoc')}</p>
				<div class="note warn">{t('tajne.dodajUpozorenje')}</div>
				{#if formError}<div class="note bad err" role="alert">{formError}</div>{/if}
				<div class="btns">
					<Btn variant="primary" disabled={busy} onclick={submitAdd}
						>{busy ? t('tajne.sifriram') : t('tajne.dodaj')}</Btn
					>
					<Btn onclick={closeAdd}>{t('tajne.zatvori')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	.mb {
		margin-bottom: 18px;
	}

	.sm {
		font-size: 12px;
	}

	.path,
	.key {
		word-break: break-all;
	}

	.enc {
		font-size: 12.5px;
	}

	.enc :global(.chip) {
		margin-inline-start: 6px;
	}

	tr.drift td {
		background: color-mix(in srgb, var(--hi) 14%, transparent);
	}

	tr.drift td:first-child {
		box-shadow: inset 3px 0 var(--hi);
	}

	.stale {
		margin-bottom: 18px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 12px;
	}

	.btns {
		display: flex;
		gap: 12px;
		flex-wrap: wrap;
		margin-top: 14px;
	}

	.act {
		text-align: end;
	}

	.note.ok {
		background: color-mix(in srgb, var(--ok) 12%, white);
	}

	.hist,
	.res,
	.job {
		margin-top: 14px;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 50;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
	}

	.wrap {
		max-width: 560px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
	}

	h2 {
		font: 600 24px/1.1 var(--cond);
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	.f {
		display: grid;
		gap: 6px;
		margin-bottom: 12px;
		font-size: 13px;
	}

	.f input {
		font: inherit;
		border: 2px solid var(--ink);
		padding: 6px 8px;
	}

	.err {
		margin-top: 12px;
	}
</style>
