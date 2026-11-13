<script lang="ts">
	import { goto } from '$app/navigation';
	import { can, canCluster, viewingAs } from '#lib/access.ts';
	import { api, describe, type BackupSummary, type BackupTarget, type ServiceSummary } from '#lib/api.ts';
	import { DEFAULT_KEEP, effectiveKeep, effectiveMode } from '#lib/backup/backup.ts';
	import DeletedServices from '#lib/backup/DeletedServices.svelte';
	import { when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let rows = $state<BackupSummary[] | null>(null);
	let services = $state<Record<string, ServiceSummary>>({});
	let target = $state<BackupTarget | null>(null);
	let error = $state<string | null>(null);
	let jobError = $state<string | null>(null);
	/** sažetak zadnja 24 h; null dok nije učitan ili ako čitanje ne uspije (stranica radi i bez njega) */
	let last24 = $state<{ ok: number; failed: number } | null>(null);

	/** cilj backupa i obrisani servisi traže cluster.settings; popis backupa kontroler filtrira po servisima */
	const settings = $derived(canCluster(session.me, 'cluster.settings'));

	$effect(() => {
		load();
	});

	async function load() {
		error = null;
		try {
			const [b, s, tgt, l24] = await Promise.all([
				api.backups(),
				api.services(),
				settings ? api.backupTarget() : Promise.resolve(null),
				api.backupsLast24h().catch(() => null)
			]);
			rows = [...b].sort((x, y) => x.service.localeCompare(y.service));
			services = Object.fromEntries(s.map((x) => [x.name, x]));
			target = tgt;
			last24 = l24 && typeof l24.ok === 'number' && typeof l24.failed === 'number' ? l24 : null;
		} catch (e) {
			error = describe(e);
		}
	}

	async function runNow(service: string) {
		jobError = null;
		try {
			const r = await api.runBackup(service);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			jobError = describe(e);
		}
	}

	const attention = $derived((rows ?? []).filter((r) => r.issues.length > 0));
	const defaults = $derived(target?.defaults ?? DEFAULT_KEEP);

	function led(r: BackupSummary): 'ok' | 'err' | 'warn' | 'off' | 'skip' {
		if (r.lastStatus === 'failed' || r.issues.some((i) => i.severity === 'error')) return 'err';
		if (r.issues.length > 0) return 'warn';
		if (r.lastStatus === 'skipped') return 'skip';
		return r.lastStatus === 'ok' ? 'ok' : 'off';
	}

	function stored(name: string): { c: string; s: string }[] {
		return (services[name]?.containers ?? []).filter((c) => c.backup !== 'none').map((c) => ({ c: c.name, s: c.backup }));
	}

	const strategies = ['postgres', 'mariadb', 'redis', 'sqlite', 'files', 'generic', 'none'] as const;
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('backupi.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('backupi.naslov')}</h1>
	</div>
	{#if rows}
		<div class="meta">
			{t('backupi.meta', { n: rows.length })}{#if attention.length > 0},
				<b class="bad-t">{t('backupi.metaPazi', { n: attention.length })}</b>{/if}{#if last24}, <span>{t('backupi.zadnja24', last24)}</span>{/if}
		</div>
	{/if}
</div>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{:else if rows}
	<div class="stack">
		{#if settings && !target}
			<div class="note">
				<b>{t('backupi.bezCilja')}</b>{t('backupi.bezCiljaOpis')}{' '}
				<a class="u" href="/settings/backup">{t('backupi.postavi')}</a>
			</div>
		{:else if target?.offsiteInCluster}
			<div class="note bad">{t('postavke.nijeOffsite')}</div>
		{/if}

		{#if attention.length > 0}
			<Panel legend={t('backupi.pazi')} sub={t('backupi.paziPod', { n: attention.length })}>
				{#each attention as r (r.service)}
					{#each r.issues as a, i (i)}
						<div class="att">
							<Led state={a.severity === 'error' ? 'err' : 'warn'} title={a.kind} />
							<span><b class="svc">{r.service}</b> <span>{a.message}</span></span>
							<a class="u" href="/services/{r.service}?tab=backup">{t('pregled.pogledaj')}</a>
						</div>
					{/each}
				{/each}
			</Panel>
		{/if}

		<Panel legend={t('backupi.poServisu')}>
			{#if rows.length === 0}
				<p class="empty">{t('backupi.prazno')}</p>
			{:else}
				<table class="tight">
					<thead>
						<tr>
							<th class="w-led"></th>
							<th>{t('backupi.servis')}</th>
							<th>{t('backup.nacin')}</th>
							<th>{t('backupi.sprema')}</th>
							<th>{t('backupi.zadnji')}</th>
							<th>{t('backupi.snimki')}</th>
							<th>{t('backup.provjera')}</th>
							<th>{t('backupi.cuva')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each rows as r (r.service)}
							{@const k = effectiveKeep(r.backup, defaults)}
							<tr>
								<td><Led state={led(r)} title={r.lastStatus ?? ''} /></td>
								<td>
									<a class="svc u" href="/services/{r.service}?tab=backup">{r.service}</a>
									<div class="mu tiny">{r.node}</div>
								</td>
								<td>{t(`backup.nacini.${effectiveMode(r.backup)}.naslov`)}</td>
								<td>
									<span class="tags">
										{#each stored(r.service) as x (x.c)}<i>{x.c}<em>{x.s}</em></i>{:else}<span class="mu">—</span>{/each}
									</span>
								</td>
								<td>
									{#if r.state?.state === 'running'}
										<span class="run-t">{r.state.percent != null ? t('backupi.utijekuPct', { n: r.state.percent }) : t('backupi.utijeku')}</span>
										{#if r.lastOkTs}<div class="mu tiny">{t('backupi.zadnjiUspjesan', { kada: when(r.lastOkTs) })}</div>{/if}
									{:else if r.lastStatus === 'failed'}
										<span class="bad-t">{t('backup.nijeUspio')}</span>
										<div class="mu tiny">{when(r.lastTs)}</div>
									{:else if r.lastStatus === 'skipped'}
										<span class="skip-t">{t('backupi.preskocen')}</span>
										<div class="mu tiny">
											{when(r.lastTs)}{#if r.lastOkTs} · {t('backupi.zadnjiUspjesan', { kada: when(r.lastOkTs) })}{/if}
										</div>
									{:else if r.lastOkTs}
										<time datetime={r.lastOkTs}>{when(r.lastOkTs)}</time>
										<div class="mu tiny">{r.offsite ? t('backupi.ioffsite') : t('backupi.samoLokalno')}</div>
									{:else}
										<span class="mu">{t('backupi.nikad')}</span>
									{/if}
								</td>
								<td class="num">{r.snapshots}</td>
								<td>
									{#if r.verify}<span class="ok-t">{t('backupi.tjedno')}</span>{:else}<span class="mu">{t('backupi.iskljucena')}</span>{/if}
								</td>
								<td class="mu keep">{t('backupi.cuvaVrijednost', { l: k.local, d: k.daily, w: k.weekly, m: k.monthly })}</td>
								<td class="end">
									{#if can(session.me, 'svc.backup', r.service)}
										<button
											type="button"
											class="u linkbtn"
											disabled={viewingAs(session.me)}
											aria-label={t('backupi.sadaZa', { ime: r.service })}
											onclick={() => runNow(r.service)}>{t('backupi.sada')}</button
										>
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			{#if jobError}<div class="note bad job-err" role="alert">{jobError}</div>{/if}
		</Panel>

		{#if settings}<DeletedServices />{/if}

		<Panel legend={t('backupi.strategije')} sub={t('backup.strategijeOpis')}>
			<table class="tight strat">
				<thead>
					<tr>
						<th>{t('backup.strategija')}</th>
						<th>{t('backupi.prepoznaje')}</th>
						<th>{t('backupi.backup')}</th>
						<th>{t('backupi.vracanje')}</th>
						<th>{t('backupi.online')}</th>
					</tr>
				</thead>
				<tbody>
					{#each strategies as s (s)}
						<tr>
							<td><b>{s === 'generic' ? t('backupi.tablica.generic.naziv') : s}</b></td>
							<td class="mu">{t(`backupi.tablica.${s}.po`)}</td>
							{#each ['backup', 'vracanje'] as col (col)}
								<td>{#if s === 'none'}<span class="mu">—</span>{:else}<code>{t(`backupi.tablica.${s}.${col}`)}</code>{/if}</td>
							{/each}
							<td>{t(`backupi.tablica.${s}.online`)}</td>
						</tr>
					{/each}
				</tbody>
			</table>
		</Panel>

		<div class="g2">
			<Panel legend={t('backupi.odrediste')}>
				<div class="att">
					<Led state="ok" />
					<span>{t('backupi.lokalno')}</span>
					<span class="mu">{t('backupi.lokalnoN', { n: defaults.local })}</span>
				</div>
				<!-- cilj backupa vidi samo cluster.settings -->
				{#if settings}
					<div class="att">
						<Led state={target ? (target.offsiteInCluster ? 'warn' : 'ok') : 'off'} />
						<span>{#if target}{t('backupi.restic')} <code>{target.url}</code>{:else}{t('backupi.offsiteNema')}{/if}</span>
						<span class="mu">{t('backupi.offsiteN', { d: defaults.daily, w: defaults.weekly, m: defaults.monthly })}</span>
					</div>
				{/if}
				{#snippet foot()}
					<span>{t('backupi.odredisteFoot')}</span>
					{#if settings}<a class="u" href="/settings/backup">{t('backupi.uredi')}</a>{/if}
				{/snippet}
			</Panel>
			<Panel legend={t('backupi.pravila')}>
				<dl class="rules">
					<dt>{t('backupi.pravilo.zakljucavanje')}</dt>
					<dd>{t('backupi.pravilo.zakljucavanjeOpis')}</dd>
					<dt>{t('backupi.pravilo.raspored')}</dt>
					<dd>{t('backupi.pravilo.rasporedOpis')}</dd>
					<dt>{t('backupi.pravilo.neuspjeh')}</dt>
					<dd>{t('backupi.pravilo.neuspjehOpis')}</dd>
					<dt>{t('backupi.pravilo.manifest')}</dt>
					<dd>{t('backupi.pravilo.manifestOpis')}</dd>
				</dl>
			</Panel>
		</div>
	</div>
{:else}
	<p class="mu">{t('backup.ucitavam')}</p>
{/if}

<style>
	.w-led {
		width: 24px;
	}

	.run-t,
	.skip-t {
		color: var(--ink);
		font-style: italic;
	}

	.svc {
		font-weight: 500;
	}

	.tiny {
		font-size: 11.5px;
	}

	.tags {
		display: flex;
		flex-wrap: wrap;
		gap: 4px;
	}

	.tags i {
		font-style: normal;
		font-size: 11.5px;
		border: 1.5px solid var(--soft);
		padding: 0 6px;
		white-space: nowrap;
	}

	.tags em {
		font-style: normal;
		color: var(--mu);
		margin-inline-start: 6px;
	}

	.num {
		font-variant-numeric: tabular-nums;
	}

	.keep {
		white-space: nowrap;
		font-size: 12.5px;
	}

	.end {
		text-align: end;
	}

	.linkbtn {
		background: none;
		border: 0;
		font-size: 13px;
	}

	.strat code {
		font-size: 12px;
	}

	.rules {
		display: grid;
		grid-template-columns: 140px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 12.5px;
	}

	.rules dt {
		color: var(--mu);
	}

	.job-err {
		margin-top: 12px;
	}
</style>
