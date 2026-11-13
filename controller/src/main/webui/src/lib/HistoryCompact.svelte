<script lang="ts">
	import { goto } from '$app/navigation';
	import { canResolveDrift, viewingAs } from '#lib/access.ts';
	import { api, describe, type CommitInfo, type Drift, type RunningJob } from '#lib/api.ts';
	import { short, when } from '#lib/format.ts';
	import {
		acceptedInfo,
		backupLabel,
		caddyOverwriteInfo,
		driftActionsBlocked,
		driftKey,
		driftTitle,
		overwriteQuestion,
		sourceLabel
	} from '#lib/history.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/** Sažeta povijest za Pregled: drift s akcijama (kao DriftBanner), poslovi u tijeku i zadnji commiti. */
	interface Props {
		commits: CommitInfo[];
		drifts: Drift[];
		running: RunningJob[];
		/** nakon uspješne drift akcije; roditelj ponovno učitava */
		onchanged: () => void | Promise<void>;
	}

	let { commits, drifts, running, onchanged }: Props = $props();

	let busy = $state(false);
	/** „prikaži kao“: akcije drifta su onemogućene; bez prava (svc.deploy, cluster.settings) se ne prikazuju */
	const readOnly = $derived(viewingAs(session.me));
	let error = $state<string | null>(null);
	let confirmOverwrite = $state<Drift | null>(null);
	/** napomena nakon pregazivanja drifta preuzetog noda (profil kroz ojačavanje) */
	let notice = $state<string | null>(null);

	async function act(action: () => Promise<unknown>) {
		busy = true;
		error = null;
		notice = null;
		try {
			await action();
			await onchanged();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	// Caddy: „ništa nije commitano“, greška primjene i upozorenja spremanja
	const accept = (d: Drift) =>
		act(async () => {
			const r = await api.acceptDrift(d.kind, d.subject);
			if (d.kind === 'caddy' && (!r.commit || r.applyError || r.warnings?.length)) notice = acceptedInfo(r);
		});

	function overwrite() {
		const d = confirmOverwrite;
		confirmOverwrite = null;
		if (d) {
			return act(async () => {
				const r = await api.overwriteDrift(d.kind, d.subject);
				// drift noda je posao: vodi na njega
				if (d.kind === 'node' && r?.jobId) await goto(`/jobs/${encodeURIComponent(r.jobId)}`);
				else if (d.kind === 'node' && r?.note) notice = r.note;
				else if (d.kind === 'caddy' && r?.applyError) notice = caddyOverwriteInfo(r, d.subject);
			});
		}
	}
</script>

{#if commits.length === 0 && drifts.length === 0 && running.length === 0}
	<p class="mu">{t('povijest.prazno')}</p>
{/if}
{#each drifts as d (driftKey(d))}
	<div class="cmt drift">
		<i></i>
		<p>{driftTitle(d)}</p>
		<small>{t('povijest.driftNijeUGitu', { kad: when(d.detectedAt) })}</small>
		{#if d.acceptBlocked}<small class="blk">{t('povijest.nijeMoguce', { razlog: d.acceptBlocked })}</small>
		{:else if driftActionsBlocked(d)}<small class="blk">{driftActionsBlocked(d)}</small>{/if}
		{#if canResolveDrift(session.me, d)}
			<div class="btns acts">
				<Btn
					variant="dark"
					disabled={busy || readOnly || !!d.acceptBlocked || !!driftActionsBlocked(d)}
					onclick={() => accept(d)}>{t('povijest.prihvati')}</Btn
				>
				<Btn disabled={busy || readOnly || !!driftActionsBlocked(d)} onclick={() => (confirmOverwrite = d)}
					>{t('povijest.pregazi')}</Btn
				>
			</div>
		{/if}
	</div>
{/each}
{#each running as r (r.jobId)}
	<a class="cmt now" href="/jobs/{encodeURIComponent(r.jobId)}">
		<i></i>
		<p>{r.title}</p>
		<small>{t('povijest.uTijeku', { kad: when(r.startedAt) })}</small>
	</a>
{/each}
{#each commits as c (c.id)}
	<a class="cmt" href="/history?commit={c.id}">
		<i></i>
		<p>{c.message}</p>
		<small>
			{short(c.id)}, {when(c.time)}, {c.author}
			<span class="src" title={t('povijest.izvorNapomena')}>{sourceLabel(c.source)}</span
			>{#if c.backupTs}, {backupLabel(c)}{/if}
		</small>
	</a>
{/each}
{#if notice}<p class="mu" role="status">{notice}</p>{/if}
{#if error}<p class="err" role="alert">{error}</p>{/if}

<Confirm
	open={confirmOverwrite !== null}
	message={confirmOverwrite
		? overwriteQuestion(confirmOverwrite)
		: ''}
	confirmLabel={t('povijest.pregaziDa')}
	onconfirm={overwrite}
	oncancel={() => (confirmOverwrite = null)}
/>

<style>
	.acts {
		margin-top: 8px;
	}

	.blk {
		display: block;
	}

	.src {
		border: 1px solid var(--ink);
		padding: 0 4px;
		margin-inline-start: 4px;
		font-size: 10.5px;
	}
</style>
