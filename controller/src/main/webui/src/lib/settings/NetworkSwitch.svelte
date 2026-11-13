<script lang="ts">
	import { onDestroy } from 'svelte';
	import { pollJob } from '#lib/adopt.ts';
	import { api, describe, type JobSnapshot, type NetworkPreflight, type NetworkStatus } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { NETWORKS, confirmReady, problemText, riskCodes } from '#lib/settings/network.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import JobSteps from '#lib/ui/JobSteps.svelte';
	import { focusTrap } from '#lib/ui/focusTrap.ts';
	import { portal } from '#lib/ui/portal.ts';

	/**
	 * Postavke → Klaster → Mreža: WireGuard ili Swarm overlay. Odabir druge mreže pokreće provjeru (blokade crveno,
	 * rizici s kvačicom, plan po nodeu), a prebacivanje se potvrđuje upisom imena klastera. Dok prijelaz traje ili nakon
	 * neuspjeha banner nudi „Nastavi“ i „Vrati na …“.
	 */
	interface Props {
		/** ime klastera: potvrda upisom */
		clusterName: string;
		/** „Prikaži kao“: samo čitanje */
		readonly?: boolean;
		/** poziva se kad posao završi (stranica ponovno učita postavke) */
		onchanged?: () => void;
	}

	let { clusterName, readonly = false, onchanged = () => {} }: Props = $props();

	let status = $state<NetworkStatus | null>(null);
	let error = $state<string | null>(null);
	let target = $state<string | null>(null);
	/** dijalog pokreće novi prijelaz (ili povratak) ili nastavlja prijelaz u tijeku */
	let mode = $state<'start' | 'resume'>('start');
	let preflight = $state<NetworkPreflight | null>(null);
	let checking = $state(false);
	let accepted = $state<string[]>([]);
	let typed = $state('');
	let starting = $state(false);
	let job = $state<JobSnapshot | null>(null);
	let stopPoll: (() => void) | null = null;

	onDestroy(() => stopPoll?.());

	$effect(() => {
		load();
	});

	async function load() {
		try {
			status = await api.networkStatus();
			if (status.jobId && job?.id !== status.jobId) follow(status.jobId);
		} catch (e) {
			error = describe(e);
		}
	}

	const running = $derived(job ? job.status === 'running' : !!status?.jobId);
	const migration = $derived(status?.migration ?? null);
	const busy = $derived(readonly || running || starting || checking);
	const ready = $derived(confirmReady(preflight, accepted, typed, clusterName));

	function follow(jobId: string) {
		stopPoll?.();
		stopPoll = pollJob(
			jobId,
			api.job,
			(j) => {
				job = j;
				if (j.status !== 'running') {
					void load();
					onchanged();
				}
			},
			1500,
			(e) => (error = describe(e))
		);
	}

	async function check(to: string, how: 'start' | 'resume' = 'start') {
		if (!status || (how === 'start' && !status.migration && to === status.network)) return;
		mode = how;
		target = to;
		preflight = null;
		accepted = [];
		typed = '';
		error = null;
		checking = true;
		try {
			preflight = await api.networkPreflight(to);
		} catch (e) {
			error = describe(e);
			target = null;
		} finally {
			checking = false;
		}
	}

	function close() {
		target = null;
		preflight = null;
	}

	function toggleRisk(code: string, on: boolean) {
		accepted = on ? [...new Set([...accepted, code])] : accepted.filter((c) => c !== code);
	}

	async function start(to: string, risks: string[]) {
		if (!status) return;
		starting = true;
		error = null;
		try {
			const r = await api.startNetworkSwitch({ to, expectedHead: status.head, acceptRisks: risks });
			close();
			follow(r.jobId);
		} catch (e) {
			error = describe(e);
		} finally {
			starting = false;
		}
	}

	async function resume(risks: string[]) {
		if (!status) return;
		starting = true;
		error = null;
		try {
			const r = await api.resumeNetworkSwitch(status.head, risks);
			close();
			follow(r.jobId);
		} catch (e) {
			error = describe(e);
		} finally {
			starting = false;
		}
	}

	/** „Nastavi“ i „Vrati“ idu kroz provjeru i potvrdu kao i svako prebacivanje. */
	function resumeDialog() {
		if (migration) void check(migration.to, 'resume');
	}

	function revert() {
		if (migration) void check(migration.from);
	}

	function confirm() {
		if (!target) return;
		if (mode === 'resume') void resume(accepted);
		else void start(target, accepted);
	}

	function where(node: string | null): string {
		return node ?? t('klaster.mrezaKlaster');
	}
</script>

<svelte:window
	onkeydown={(e) => {
		if (target && e.key === 'Escape' && !starting) close();
	}}
/>

<div class="field">
	<span class="flabel">{t('klaster.mreza')}</span>
	<div class="radio" role="radiogroup" aria-label={t('klaster.mreza')}>
		{#each NETWORKS as n (n)}
			<label
				><input
					type="radio"
					name="cl-net"
					value={n}
					checked={status?.network === n}
					disabled={!status || busy || !!migration}
					onchange={() => check(n)}
				/>{t(`klaster.mreze.${n}`)}</label
			>
		{/each}
	</div>
</div>
<p class="small mu">{t('klaster.mrezaOpis')}</p>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{/if}

{#if migration && !running}
	<div class="note {migration.failedNode ? 'bad' : 'warn'} banner" data-testid="network-banner">
		<p>
			{t('klaster.mrezaPrijelaz', {
				od: t(`klaster.mreze.${migration.from}`),
				na: t(`klaster.mreze.${migration.to}`),
				gotovo: migration.done.length,
				ukupno: migration.done.length + migration.pending.length
			})}
		</p>
		{#if migration.failedNode}
			<p>{t('klaster.mrezaStalo', { node: migration.failedNode, greska: migration.error ?? '' })}</p>
		{/if}
		<div class="btns">
			<Btn variant="primary" disabled={readonly || starting} onclick={resumeDialog}>{t('klaster.mrezaNastavi')}</Btn>
			<Btn disabled={readonly || starting} onclick={revert}
				>{t('klaster.mrezaVrati', { mreza: t(`klaster.mreze.${migration.from}`) })}</Btn
			>
		</div>
	</div>
{/if}

{#if job}
	<div class="job" data-testid="network-job">
		<h3 class="s">{t('klaster.mrezaPosao')}</h3>
		<JobSteps steps={job.steps} />
		{#if job.status === 'ok'}
			<div class="note ok" role="status">{t('klaster.mrezaGotovo')}</div>
		{:else if job.status !== 'running'}
			<div class="note bad" role="alert">{t('klaster.mrezaNijeUspjelo')}</div>
		{/if}
		<a href="/jobs/{job.id}">{job.id}</a>
	</div>
{/if}

{#if target}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="net-title" use:focusTrap>
				<h2 id="net-title">{t('klaster.mrezaDijalog', { mreza: t(`klaster.mreze.${target}`) })}</h2>
				{#if checking || !preflight}
					<p class="mu">{t('klaster.mrezaProvjera')}</p>
				{:else}
					{#if preflight.blockers.length > 0}
						<div class="note bad" data-testid="net-blockers">
							<b>{t('klaster.mrezaBlokade')}</b>
							<ul>
								{#each preflight.blockers as b, i (i)}
									<li><b>{where(b.node)}</b>: {problemText(b)}</li>
								{/each}
							</ul>
						</div>
					{/if}
					{#if preflight.warnings.length > 0}
						<div class="note warn" data-testid="net-risks">
							<b>{t('klaster.mrezaRizici')}</b>
							<ul>
								{#each preflight.warnings as w, i (i)}
									<li><b>{where(w.node)}</b>: {problemText(w)}</li>
								{/each}
							</ul>
							{#each riskCodes(preflight) as code (code)}
								<label class="chk"
									><input
										type="checkbox"
										checked={accepted.includes(code)}
										onchange={(e) => toggleRisk(code, e.currentTarget.checked)}
									/>{t('klaster.mrezaPrihvacam', { rizik: code })}</label
								>
							{/each}
						</div>
					{/if}
					<h3 class="s">{t('klaster.mrezaPlan')}</h3>
					<table class="tight" data-testid="net-plan">
						<tbody>
							{#each preflight.plan as p (p.node)}
								<tr>
									<td>{p.node}</td>
									<td class="mu"
										>{p.services.length === 0
											? t('klaster.mrezaBezServisa')
											: p.services.map((s) => t('klaster.mrezaPrekid', { servis: s })).join(', ')}</td
									>
								</tr>
							{/each}
						</tbody>
					</table>
					<label class="typed">
						<span>{t('klaster.mrezaUpisi', { ime: clusterName })}</span>
						<input type="text" autocomplete="off" spellcheck="false" bind:value={typed} />
					</label>
				{/if}
				<div class="btns">
					<Btn variant="danger" disabled={!ready || starting} onclick={confirm}
						>{t('klaster.mrezaPrebaci')}</Btn
					>
					<Btn disabled={starting} onclick={close}>{t('klaster.mrezaOdustani')}</Btn>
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

	.small {
		font-size: 12.5px;
		margin: 6px 0 0;
	}

	.banner p {
		margin: 0 0 8px;
	}

	.btns {
		display: flex;
		gap: 12px;
		flex-wrap: wrap;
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

	.box ul {
		margin: 6px 0;
		padding-inline-start: 18px;
	}

	.chk {
		display: flex;
		gap: 8px;
		align-items: center;
		margin-top: 6px;
	}

	.typed {
		display: grid;
		gap: 6px;
		margin: 14px 0 18px;
		font-size: 13px;
	}

	.typed input {
		font: inherit;
		border: 2px solid var(--ink);
		padding: 6px 8px;
	}
</style>
