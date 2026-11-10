<script lang="ts">
	import { api, describe, type CommitInfo, type Drift, type RunningJob } from '#lib/api.ts';
	import { short, when } from '#lib/format.ts';
	import { backupLabel, sourceLabel } from '#lib/history.ts';
	import { t } from '#lib/i18n/t.ts';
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
	let error = $state<string | null>(null);
	let confirmOverwrite = $state<Drift | null>(null);

	async function act(action: () => Promise<unknown>) {
		busy = true;
		error = null;
		try {
			await action();
			await onchanged();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	const accept = (d: Drift) => act(() => api.acceptDrift(d.service));

	function overwrite() {
		const d = confirmOverwrite;
		confirmOverwrite = null;
		if (d) return act(() => api.overwriteDrift(d.service));
	}
</script>

{#if commits.length === 0 && drifts.length === 0 && running.length === 0}
	<p class="mu">{t('povijest.prazno')}</p>
{/if}
{#each drifts as d (d.service)}
	<div class="cmt drift">
		<i></i>
		<p>{t('povijest.drift', { servis: d.service, node: d.node })}</p>
		<small>{t('povijest.driftNijeUGitu', { kad: when(d.detectedAt) })}</small>
		<div class="btns acts">
			<Btn variant="dark" disabled={busy} onclick={() => accept(d)}>{t('povijest.prihvati')}</Btn>
			<Btn disabled={busy} onclick={() => (confirmOverwrite = d)}>{t('povijest.pregazi')}</Btn>
		</div>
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
{#if error}<p class="err" role="alert">{error}</p>{/if}

<Confirm
	open={confirmOverwrite !== null}
	message={confirmOverwrite
		? t('povijest.pregaziPotvrda', { servis: confirmOverwrite.service, node: confirmOverwrite.node })
		: ''}
	confirmLabel={t('povijest.pregaziDa')}
	onconfirm={overwrite}
	oncancel={() => (confirmOverwrite = null)}
/>

<style>
	.acts {
		margin-top: 8px;
	}

	.src {
		border: 1px solid var(--ink);
		padding: 0 4px;
		margin-left: 4px;
		font-size: 10.5px;
	}
</style>
