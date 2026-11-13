<script lang="ts">
	import { page } from '$app/state';
	import { api, ApiError, describe, type JobSnapshot } from '#lib/api.ts';
	import { pollJob } from '#lib/adopt.ts';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import JobSteps from '#lib/ui/JobSteps.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	const id = $derived(page.params.id ?? '');

	let job = $state<JobSnapshot | null>(null);
	let error = $state<string | null>(null);

	$effect(() => {
		const current = id;
		job = null;
		error = null;
		let stop = () => {};
		stop = pollJob(
			current,
			api.job,
			(j) => {
				job = j;
				error = null;
			},
			2000,
			(e) => {
				if (e instanceof ApiError && e.status === 404) {
					error = t('posao.nePostoji', { id: current });
					stop();
				} else {
					error = describe(e);
				}
			}
		);
		return () => stop();
	});

	const led = { running: 'warn', ok: 'ok', failed: 'err', 'rolled-back': 'drift' } as const;
	const chip = { running: 'primary', ok: 'ok', failed: 'dark', 'rolled-back': 'drift' } as const;

	const tail = $derived(
		job
			? job.log
					.trimEnd()
					.split('\n')
					.slice(-12)
					.join('\n')
			: ''
	);
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('posao.mrvice', { id })}</div>
		<h1>
			{#if job}<Led state={led[job.status]} />{/if}
			{job?.title ?? id}
		</h1>
	</div>
	{#if job}
		<div class="meta">
			<Chip variant={chip[job.status]}>{t(`posao.stanje.${job.status}`)}</Chip>
			{t('posao.pocetak', { vrijeme: when(job.startedAt) })}{#if job.finishedAt}, {t('posao.kraj', {
					vrijeme: when(job.finishedAt)
				})}{/if}
		</div>
	{/if}
</div>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{/if}

{#if job}
	{#if job.status === 'rolled-back'}
		<div class="note rolled" role="status">{t('posao.vraceno')}</div>
	{:else if job.status === 'failed'}
		<div class="note bad" role="alert"><b>{t('posao.neuspjelo')}</b><pre>{tail}</pre></div>
	{:else if job.status === 'ok'}
		<div class="note info" role="status">{t('posao.uspjelo')}</div>
	{/if}

	<div class="g2 body">
		<Panel legend={t('posao.koraci')} sub={String(job.steps.length)}>
			<JobSteps steps={job.steps} />
		</Panel>
		<Code title={t('posao.log')} meta={t(`posao.stanje.${job.status}`)} text={job.log} />
	</div>
{/if}

<style>
	h1 :global(.led) {
		width: 14px;
		height: 14px;
		vertical-align: 6px;
		margin-inline-end: 6px;
	}

	.meta :global(.chip) {
		margin-inline-end: 8px;
	}

	.note {
		margin-bottom: 22px;
	}

	.note.rolled {
		border-color: var(--or2);
		background: repeating-linear-gradient(135deg, #fff0e6 0 8px, #ffe3d1 8px 16px);
		color: var(--or2);
		font-weight: 700;
	}

	.body {
		align-items: start;
	}
</style>
