<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { api, ValidationError, type CommitInfo, type Drift, type RunningJob } from '#lib/api.ts';
	import { short, when } from '#lib/format.ts';
	import RestoreDialog from '#lib/backup/RestoreDialog.svelte';
	import {
		acceptedInfo,
		backupLabel,
		caddyOverwriteInfo,
		canRollback,
		driftActionsBlocked,
		driftKey,
		driftTitle,
		nodeOverwriteInfo,
		overwriteQuestion,
		parseDriftKey,
		sourceLabel
	} from '#lib/history.ts';
	import { t } from '#lib/i18n/t.ts';
	import { can, canResolveDrift, viewingAs } from '#lib/access.ts';
	import { refreshStatus, session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	type Selection = { kind: 'commit'; commit: CommitInfo } | { kind: 'drift'; drift: Drift } | null;

	let commits = $state<CommitInfo[]>([]);
	let drifts = $state<Drift[]>([]);
	let running = $state<RunningJob[]>([]);
	let selected = $state<Selection>(null);
	let diff = $state('');
	let error = $state<string | null>(null);
	let info = $state<string | null>(null);
	let busy = $state(false);
	/** drift čije pregazivanje čeka potvrdu */
	let confirmOverwrite = $state<Drift | null>(null);
	/** commit za koji je otvoren dijalog „Vrati na stanje prije“ */
	let rollbackFor = $state<CommitInfo | null>(null);
	/** „prikaži kao“ je samo za čitanje */
	const readOnly = $derived(viewingAs(session.me));
	/** povratak na stanje prije commita traži `svc.restore` na servisu commita (kontroler isto provjerava) */
	const mayRollback = (c: CommitInfo) => canRollback(c) && can(session.me, 'svc.restore', c.service);

	onMount(() => {
		reload(page.url.searchParams.get('commit'), page.url.searchParams.get('drift'));
	});

	async function reload(commitId: string | null, driftParam: string | null) {
		try {
			const [tl, dr] = await Promise.all([api.history(100), api.drift()]);
			commits = tl.commits;
			running = tl.running;
			drifts = dr;
			const wanted = driftParam ? parseDriftKey(driftParam) : null;
			const d = wanted ? drifts.find((x) => driftKey(x) === wanted) : undefined;
			const c = commitId ? commits.find((x) => x.id.startsWith(commitId)) : undefined;
			if (d) selectDrift(d);
			else if (c) await selectCommit(c);
			else if (drifts[0]) selectDrift(drifts[0]);
			else if (commits[0]) await selectCommit(commits[0]);
		} catch (e) {
			error = message(e);
		}
	}

	function message(e: unknown): string {
		return t('greska.opcenito', { poruka: e instanceof Error ? e.message : String(e) });
	}

	function selectDrift(d: Drift) {
		selected = { kind: 'drift', drift: d };
		diff = d.diff;
	}

	async function selectCommit(c: CommitInfo) {
		selected = { kind: 'commit', commit: c };
		diff = '';
		try {
			diff = (await api.diff(c.id)).diff;
		} catch (e) {
			error = message(e);
		}
	}

	/** Prihvaćanje koje kontroler odbija bez izričite potvrde (kao u bannerima): ponavlja se s potvrđenom opcijom. */
	let confirmAccept = $state<{
		drift: Drift;
		message: string;
		label: string;
		opts: { revertUnapplied?: boolean; acceptMissingEnv?: boolean };
	} | null>(null);

	/** 422 koji traži potvrdu: noviji Caddy još nije primijenjen ili .env na nodeu nedostaje */
	function needsConfirm(d: Drift, e: unknown, opts: { revertUnapplied?: boolean; acceptMissingEnv?: boolean }) {
		if (!(e instanceof ValidationError)) return false;
		const codes = e.violations.map((v) => v.code);
		if (codes.includes('CADDY_NOT_APPLIED') && !opts.revertUnapplied) {
			confirmAccept = {
				drift: d,
				message: t('driftBanner.caddyPonisti', { edge: d.subject }),
				label: t('driftBanner.caddyPonistiDa'),
				opts: { ...opts, revertUnapplied: true }
			};
			return true;
		}
		if (codes.includes('ENV_MISSING_ON_NODE') && !opts.acceptMissingEnv) {
			confirmAccept = {
				drift: d,
				message: t('driftBanner.envNedostaje', { ime: d.subject }),
				label: t('driftBanner.envNedostajeDa'),
				opts: { ...opts, acceptMissingEnv: true }
			};
			return true;
		}
		return false;
	}

	async function act(
		d: Drift,
		action: 'accept' | 'overwrite',
		opts: { revertUnapplied?: boolean; acceptMissingEnv?: boolean } = {}
	) {
		busy = true;
		error = null;
		info = null;
		try {
			if (action === 'accept') {
				let r;
				try {
					r = await api.acceptDrift(d.kind, d.subject, opts);
				} catch (e) {
					if (needsConfirm(d, e, opts)) return;
					throw e;
				}
				info = acceptedInfo(r);
				await reload(r.commit, null);
			} else if (d.kind === 'node') {
				// drift noda je posao (ponovna primjena profila, instalacija backupa): vodi na njega
				const r = await api.overwriteDrift(d.kind, d.subject);
				if (r?.jobId) {
					await goto(`/jobs/${encodeURIComponent(r.jobId)}`);
					return;
				}
				info = nodeOverwriteInfo(r);
				await reload(null, null);
			} else if (d.kind === 'caddy') {
				info = caddyOverwriteInfo(await api.overwriteDrift(d.kind, d.subject), d.subject);
				await reload(null, null);
			} else {
				await api.overwriteDrift(d.kind, d.subject);
				info = t('povijest.pregazeno', { servis: d.subject });
				await reload(null, null);
			}
			await refreshStatus();
		} catch (e) {
			error = message(e);
		} finally {
			busy = false;
		}
	}

	const isSel = (s: Selection, key: string) =>
		s !== null && (s.kind === 'drift' ? 'd:' + driftKey(s.drift) : 'c:' + s.commit.id) === key;

	/** Naslov koda drifta: direktorij servisa, Caddyfile ili datoteka noda. */
	function driftPath(d: Drift): string {
		if (d.kind === 'caddy') {
			return d.files.some((f) => f.startsWith('conf/')) ? 'Caddyfile, caddy/conf/' : 'Caddyfile';
		}
		if (d.kind === 'node') return t('driftNoda.razlika');
		return `services/${d.subject}/`;
	}
</script>

<div class="ph"><h1>{t('povijest.naslov')}</h1><div class="meta">{t('povijest.grana')} <b>main</b></div></div>

{#if error}
	<div class="note bad msg" role="alert">{error}</div>
{/if}
{#if info}
	<div class="note info msg" role="status">{info}</div>
{/if}

<div class="gh">
	<Panel legend={t('povijest.commiti')}>
		{#if commits.length === 0 && drifts.length === 0 && running.length === 0}
			<p class="mu">{t('povijest.prazno')}</p>
		{/if}
		{#each drifts as d (driftKey(d))}
			<button type="button" class="cmt drift" class:sel={isSel(selected, 'd:' + driftKey(d))} onclick={() => selectDrift(d)}>
				<i></i>
				<p>{driftTitle(d)}</p>
				<small>{t('povijest.driftNijeUGitu', { kad: when(d.detectedAt) })}</small>
			</button>
		{/each}
		{#each running as r (r.jobId)}
			<a class="cmt now" href="/jobs/{encodeURIComponent(r.jobId)}">
				<i></i>
				<p>{r.title}</p>
				<small>{t('povijest.uTijeku', { kad: when(r.startedAt) })}</small>
			</a>
		{/each}
		{#each commits as c (c.id)}
			<button type="button" class="cmt" class:sel={isSel(selected, 'c:' + c.id)} onclick={() => selectCommit(c)}>
				<i></i>
				<p>{c.message}</p>
				<small
					>{c.shortId}, {when(c.time)}, {c.author}
					<span class="src" title={t('povijest.izvorNapomena')}>{sourceLabel(c.source)}</span
						>{#if c.backupTs}, {backupLabel(c)}{/if}</small
				>
			</button>
		{/each}
	</Panel>

	<div class="sh">
		<div class="detail">
			{#if selected === null}
				<p class="mu">{t('povijest.odaberi')}</p>
			{:else if selected.kind === 'drift'}
				{@const d = selected.drift}
				<h2>{driftTitle(d)}</h2>
				<p class="mu sub">{t('povijest.driftNijeUGitu', { kad: when(d.detectedAt) })}</p>
				<Code title={driftPath(d)} meta={t('povijest.gitVsNode', { node: d.node })} text={diff} diff />
				{#if d.acceptBlocked}
					<p class="err blk">{t('povijest.nijeMoguce', { razlog: d.acceptBlocked })}</p>
				{:else if driftActionsBlocked(d)}
					<p class="mu blk">{driftActionsBlocked(d)}</p>
				{/if}
				{#if canResolveDrift(session.me, d)}
					<div class="btns acts">
						<Btn
							variant="dark"
							disabled={busy || readOnly || !!d.acceptBlocked || !!driftActionsBlocked(d)}
							onclick={() => act(d, 'accept')}>{t('povijest.prihvati')}</Btn
						>
						<Btn disabled={busy || readOnly || !!driftActionsBlocked(d)} onclick={() => (confirmOverwrite = d)}
							>{t('povijest.pregazi')}</Btn
						>
					</div>
					<p class="mu hint">{t('povijest.pregaziOpis')}</p>
				{/if}
			{:else}
				{@const c = selected.commit}
				<h2>{c.message}</h2>
				<p class="mu sub">
					{c.shortId}, {when(c.time)}, {c.author},
					{t('povijest.izvor')}:
					<span class="src" title={t('povijest.izvorNapomena')}>{sourceLabel(c.source)}</span
					>{#if c.backupTs}, {backupLabel(c)}{/if}
				</p>
				{#if c.service || mayRollback(c)}
					<div class="btns acts">
						{#if c.service}<a class="u" href="/services/{c.service}">{t('povijest.otvoriServis')}</a>{/if}
						{#if mayRollback(c)}
							<Btn variant="dark" disabled={readOnly} onclick={() => (rollbackFor = c)}>{t('povijest.vratiPrije')}</Btn>
						{/if}
					</div>
				{/if}
				<Code title={c.paths.join(', ') || t('povijest.datoteke')} meta={c.shortId} text={diff} diff />
			{/if}
		</div>
	</div>
</div>

{#if rollbackFor && rollbackFor.service && rollbackFor.backupTs}
	<RestoreDialog
		service={rollbackFor.service}
		node=""
		nodes={[]}
		ts={rollbackFor.backupTs}
		rollback={{ commit: rollbackFor.id, shortId: rollbackFor.shortId }}
		onclose={() => (rollbackFor = null)}
	/>
{/if}

<Confirm
	open={confirmOverwrite !== null}
	message={confirmOverwrite
		? overwriteQuestion(confirmOverwrite)
		: ''}
	confirmLabel={t('povijest.pregaziDa')}
	onconfirm={() => {
		const d = confirmOverwrite;
		confirmOverwrite = null;
		if (d) act(d, 'overwrite');
	}}
	oncancel={() => (confirmOverwrite = null)}
/>

<Confirm
	open={confirmAccept !== null}
	message={confirmAccept?.message ?? ''}
	confirmLabel={confirmAccept?.label ?? ''}
	onconfirm={() => {
		const c = confirmAccept;
		confirmAccept = null;
		if (c) act(c.drift, 'accept', c.opts);
	}}
	oncancel={() => (confirmAccept = null)}
/>

<style>
	.msg {
		margin-bottom: 22px;
	}

	.detail {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px;
		min-width: 0;
	}

	h2 {
		font-size: 16px;
		margin-bottom: 4px;
	}

	.sub {
		font-size: 12.5px;
		margin-bottom: 18px;
	}

	.acts {
		margin-top: 18px;
	}

	.src {
		border: 1px solid var(--ink);
		padding: 0 4px;
		margin-inline-start: 4px;
		font-size: 10.5px;
	}

	.hint {
		font-size: 12px;
		margin-top: 12px;
	}

	.blk {
		margin-top: 12px;
	}
</style>
