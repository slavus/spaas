<script lang="ts">
	import { onDestroy } from 'svelte';
	import { pollJob } from '#lib/adopt.ts';
	import {
		api,
		describe,
		type JobSnapshot,
		type SelfUpgradeMarker,
		type SelfUpgradeOverview,
		type SelfUpgradePlan
	} from '#lib/api.ts';
	import { codeText } from '#lib/errorInfo.ts';
	import { ago } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import {
		blockerDetail,
		failedMarker,
		planReady,
		waitForUpgrade,
		type WaitDeps
	} from '#lib/settings/spaasUpgrade.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import JobSteps from '#lib/ui/JobSteps.svelte';
	import { focusTrap } from '#lib/ui/focusTrap.ts';
	import { portal } from '#lib/ui/portal.ts';

	/**
	 * Postavke → Klaster → Verzija spaasa: trenutna verzija, noviji tagovi izdanja (iz predmemorije, „Osvježi“ ih
	 * dohvaća u pozadini), dijalog s planom i blokadama, posao pripreme (pull, backup) pa ekran čekanja dok se kontroler
	 * ponovno pokreće. Rezultat je poruka uspjeha ili banner s razlogom povratka.
	 */
	interface Props {
		/** „Prikaži kao“: samo čitanje */
		readonly?: boolean;
		/** zamjena za testove: čekanje na restart bez stvarnih pauza */
		waitDeps?: Partial<WaitDeps>;
	}

	let { readonly = false, waitDeps = {} }: Props = $props();

	let view = $state<SelfUpgradeOverview | null>(null);
	let error = $state<string | null>(null);
	let target = $state<string | null>(null);
	let plan = $state<SelfUpgradePlan | null>(null);
	let starting = $state(false);
	let job = $state<JobSnapshot | null>(null);
	let waiting = $state<string | null>(null);
	let result = $state<{ kind: 'done' | 'timeout'; version: string } | null>(null);
	let stopPoll: (() => void) | null = null;
	let destroyed = false;
	let reloadTimer: ReturnType<typeof setTimeout> | undefined;

	onDestroy(() => {
		destroyed = true;
		stopPoll?.();
		clearTimeout(reloadTimer);
	});

	$effect(() => {
		load();
	});

	async function load() {
		try {
			const o = await api.selfUpgrade();
			view = o?.options ? o : null;
		} catch (e) {
			error = describe(e);
		}
	}

	const failed = $derived(failedMarker(view?.marker));
	const busy = $derived(readonly || starting || !!waiting || job?.status === 'running');

	async function refresh() {
		error = null;
		try {
			await api.refreshSelfUpgrade();
			clearTimeout(reloadTimer);
			reloadTimer = setTimeout(() => void load(), 3000);
			if (view) view = { ...view, options: { ...view.options, refreshing: true } };
		} catch (e) {
			error = describe(e);
		}
	}

	async function open(tag: string) {
		target = tag;
		plan = null;
		error = null;
		try {
			plan = await api.selfUpgradePlan(tag);
		} catch (e) {
			error = describe(e);
			target = null;
		}
	}

	function close() {
		target = null;
		plan = null;
	}

	async function start() {
		if (!target || !view || !planReady(plan)) return;
		const tag = target;
		const previousId = view.marker?.id ?? null;
		starting = true;
		error = null;
		try {
			const r = await api.startSelfUpgrade({ tag, expectedHead: view.head });
			close();
			stopPoll?.();
			stopPoll = pollJob(
				r.jobId,
				api.job,
				(j) => {
					job = j;
					if (j.status === 'ok') void wait(tag, previousId);
					else if (j.status !== 'running') void load();
				},
				1500,
				// kontroler se može ugasiti prije zadnjeg čitanja posla: čekanje to pokriva
				() => void wait(tag, previousId)
			);
		} catch (e) {
			error = describe(e);
		} finally {
			starting = false;
		}
	}

	async function wait(tag: string, previousId: string | null) {
		if (waiting) return;
		stopPoll?.();
		waiting = tag;
		const outcome = await waitForUpgrade(previousId, {
			publicInfo: api.publicInfo,
			overview: api.selfUpgrade,
			...waitDeps
		});
		if (destroyed) return;
		waiting = null;
		job = null;
		if (outcome.status === 'timeout') {
			result = { kind: 'timeout', version: tag };
			return;
		}
		if (outcome.status === 'done') result = { kind: 'done', version: outcome.marker.to };
		await load();
	}

	function blockerText(b: { code: string; message: string }): string {
		return blockerDetail(codeText(b.code), b.message);
	}

	function failureText(m: SelfUpgradeMarker): string {
		const razlog = m.reason ?? t('klaster.verzijaRazlogNepoznat');
		return m.status === 'failed'
			? t('klaster.verzijaNijeUspjela', { verzija: m.to, razlog })
			: t('klaster.verzijaVracena', { verzija: m.to, od: m.from, razlog });
	}
</script>

<svelte:window
	onkeydown={(e) => {
		if (target && e.key === 'Escape' && !starting) close();
	}}
/>

{#if view}
	<div class="field">
		<span class="flabel">{t('klaster.verzijaTrenutna')}</span>
		<span class="val" data-testid="spaas-version">{view.current}</span>
	</div>
	{#if view.options.image}
		<div class="field">
			<span class="flabel">{t('klaster.verzijaImage')}</span>
			<span class="val mu">{view.options.image}</span>
		</div>
	{:else}
		<div class="note warn">{t('klaster.verzijaBezImagea')}</div>
	{/if}

	{#if failed}
		<div class="note bad banner" role="alert" data-testid="upgrade-rolled-back">
			<p>{failureText(failed)}</p>
			{#if failed.formatReverted === false}
				<p>{t('klaster.verzijaFormatNijeVracen')}</p>
			{/if}
		</div>
	{/if}

	{#if result?.kind === 'done'}
		<div class="note ok" role="status" data-testid="upgrade-result">
			{t('klaster.verzijaGotovo', { verzija: result.version })}
		</div>
	{:else if result?.kind === 'timeout'}
		<div class="note warn" role="status" data-testid="upgrade-result">{t('klaster.verzijaIsteklo')}</div>
	{/if}

	{#if waiting}
		<div class="note warn" role="status" data-testid="upgrade-waiting">
			{t('klaster.verzijaCekam', { verzija: waiting })}
		</div>
	{/if}

	<div class="field">
		<span class="flabel">{t('klaster.verzijaDostupne')}</span>
		<div class="tags">
			{#if view.options.tags.length === 0}
				<span class="mu">{t('klaster.verzijaNema')}</span>
			{:else}
				{#each view.options.tags as tag (tag)}
					<Btn disabled={busy || !view.options.image} onclick={() => open(tag)}
						>{t('klaster.verzijaNadogradi', { verzija: tag })}</Btn
					>
				{/each}
			{/if}
		</div>
	</div>
	<p class="small mu">
		{#if view.options.refreshing}
			{t('klaster.verzijaOsvjezavam')}
		{:else if view.options.checkedAt}
			{t('klaster.verzijaProvjereno', { vrijeme: ago(view.options.checkedAt) })}
		{:else}
			{t('klaster.verzijaNijeProvjereno')}
		{/if}
		{#if view.options.error}
			<br />{t('klaster.verzijaGreskaRegistryja', { greska: view.options.error })}
		{/if}
	</p>
	<div class="btns">
		<Btn disabled={busy || view.options.refreshing} onclick={refresh}>{t('klaster.verzijaOsvjezi')}</Btn>
	</div>
{/if}

{#if error}
	<div class="note bad" role="alert">{error}</div>
{/if}

{#if job && job.status !== 'ok'}
	<div class="job" data-testid="upgrade-job">
		<JobSteps steps={job.steps} />
		{#if job.status !== 'running'}
			<div class="note bad" role="alert">
				{codeText(job.code) ?? t('klaster.verzijaPosaoNijeUspio')}
			</div>
		{/if}
		<a href="/jobs/{job.id}">{job.id}</a>
	</div>
{/if}

{#if target}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="su-title" use:focusTrap>
				<h2 id="su-title">{t('klaster.verzijaDijalog', { verzija: target })}</h2>
				{#if plan}
					{#if plan.blockers.length > 0}
						<div class="note bad" data-testid="upgrade-blockers">
							<b>{t('klaster.verzijaBlokade')}</b>
							<ul>
								{#each plan.blockers as b, i (i)}
									<li>{blockerText(b)}</li>
								{/each}
							</ul>
						</div>
					{/if}
					<h3 class="s">{t('klaster.verzijaPlan')}</h3>
					<ol data-testid="upgrade-plan">
						{#each plan.steps as s, i (i)}
							<li>{s}</li>
						{/each}
					</ol>
					<div class="note warn">{t('klaster.verzijaUpozorenje')}</div>
				{/if}
				<div class="btns">
					<Btn variant="danger" disabled={!planReady(plan) || starting || readonly} onclick={start}
						>{t('klaster.verzijaPotvrdi')}</Btn
					>
					<Btn disabled={starting} onclick={close}>{t('klaster.verzijaOdustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	.flabel {
		font-weight: 500;
	}

	.field {
		grid-template-columns: 150px 1fr;
	}

	.val {
		font-size: 12.5px;
		word-break: break-all;
	}

	.tags {
		display: flex;
		gap: 8px;
		flex-wrap: wrap;
	}

	.small {
		font-size: 12.5px;
		margin: 6px 0 10px;
	}

	.banner p {
		margin: 0 0 6px;
	}

	.btns {
		display: flex;
		gap: 12px;
		flex-wrap: wrap;
		margin-top: 10px;
	}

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
		max-width: 640px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px 20px;
		max-height: 85vh;
		overflow: auto;
	}

	.box ul,
	.box ol {
		margin: 6px 0 12px;
		padding-inline-start: 18px;
	}
</style>
