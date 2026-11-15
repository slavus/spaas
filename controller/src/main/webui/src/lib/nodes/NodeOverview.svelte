<script lang="ts">
	import { goto } from '$app/navigation';
	import { canCluster, viewingAs } from '../access';
	import { api, describe, type Issue, type NodeSummary, type ServiceSummary } from '../api';
	import { session } from '../session.svelte.ts';
	import { t } from '../i18n/t';
	import { num } from '../format';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Led from '../ui/Led.svelte';
	import Meter from '../ui/Meter.svelte';
	import Panel from '../ui/Panel.svelte';
	import { gb, labelChips, modeLed, nodeMode, rackCpuLabel } from './nodes';
	import NodeMetrics from './NodeMetrics.svelte';
	import Sparkline from '../charts/Sparkline.svelte';
	import UsageMeter from '../services/UsageMeter.svelte';
	import { poll } from '../live.svelte';
	import {
		ageMinutes,
		DEFAULT_THRESHOLDS,
		fmtBytes,
		fmtPct,
		hot,
		type NodeMetricsView,
		type Points
	} from '../metrics';

	/**
	 * Pregled noda: upozorenja (WG handshake s uputom), kućište s mjeračima CPU-a, RAM-a i diska (sparkline 60 min),
	 * grafovi 24 h i servisi na nodeu sa stanjem, potrošnjom i veličinom na disku. Metrike se osvježavaju svakih 15 s, a
	 * za node u agent načinu i zadnji push agenta (LED načina rada na kućištu).
	 */
	interface Props {
		node: NodeSummary;
		services: ServiceSummary[];
		issues: Issue[];
		/** starost handshakea u sekundama; undefined: nema WG peera (edge ili node prije plana 4) */
		handshake?: number | null;
	}

	let { node, services, issues, handshake }: Props = $props();

	let busy = $state(false);
	let error = $state<string | null>(null);
	let metrics = $state<NodeMetricsView | null>(null);
	/** zadnji push agenta iz osvježenog popisa nodeova i trenutak očitanja (ms) */
	let livePush = $state<{ name: string; at: string | null; checked: number } | null>(null);

	$effect(() => {
		const n = node.name;
		const agent = nodeMode(node) === 'agent';
		return poll(async () => {
			try {
				const v = await api.metricsNode(n, '24h');
				if (n === node.name) metrics = v;
			} catch {
				// bez metrika pregled ostaje kakav je bio (podaci iz popisa nodeova)
			}
			if (!agent) return;
			try {
				const me = (await api.nodes()).find((x) => x.name === n);
				if (me && n === node.name) livePush = { name: n, at: me.agentLastPush ?? null, checked: Date.now() };
			} catch {
				// LED ostaje prema zadnjem očitanju
			}
		}, 15_000);
	});

	const push = $derived(
		livePush?.name === node.name ? livePush : { name: node.name, at: node.agentLastPush ?? null, checked: Date.now() }
	);
	const modeState = $derived(modeLed(nodeMode(node), push.at, push.checked));

	const now = $derived(metrics?.now ?? null);
	const th = $derived(metrics?.thresholds ?? DEFAULT_THRESHOLDS);
	let installing = $state(false);

	/** ponovna instalacija spaas-node kao posao (napomena bez kolektora) */
	async function reinstall() {
		installing = true;
		error = null;
		try {
			const r = await api.installNode(node.name);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			installing = false;
		}
	}
	/** zadnjih 60 min serije za sparkline */
	function lastHour(p: Points | undefined): (number | null)[] {
		if (!p || p.values.length === 0) return [];
		const end = p.from + (p.values.length - 1) * p.step;
		return p.values.filter((_, i) => p.from + i * p.step >= end - 3600);
	}
	/** veličina kao df: zauzeto + slobodno za korisnike; stari kolektor bez `avail` daje ukupnu veličinu */
	const fsSize = (f: { total: number; used: number; avail: number }) => (f.avail >= 0 ? f.used + f.avail : f.total);
	/** najpuniji datotečni sustav (isti koji daje postotak diska noda) */
	const fullest = $derived(
		[...(metrics?.fs ?? [])].sort((a, b) => b.used / (fsSize(b) || 1) - a.used / (fsSize(a) || 1))[0] ?? null
	);
	const usage = $derived(new Map((metrics?.services ?? []).map((x) => [x.service, x])));
	const G = 1024 ** 3;
	/** du radi svakih 30 min; starije od 2 h znači da mjerenje kasni (kao DiskTree) */
	const DU_STALE_MIN = 120;
	const num1 = (v: number) => num(v, 1);

	const wg = $derived(issues.filter((i) => i.kind === 'wg-handshake'));
	const other = $derived(issues.filter((i) => i.kind !== 'wg-handshake'));
	const total = $derived(node.memTotalMb ?? node.hw?.memMb ?? null);
	const used = $derived(
		node.memTotalMb != null && node.memAvailableMb != null ? node.memTotalMb - node.memAvailableMb : null
	);
	const sevLed = { error: 'err', warn: 'warn', info: 'off' } as const;
	const stateLed = { ok: 'ok', drift: 'drift', 'apply-failed': 'err', 'not-applied': 'drift' } as const;

	async function resume() {
		busy = true;
		error = null;
		try {
			const r = await api.resumeProvision(node.name);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

{#if node.provisioning === 'failed'}
	<div class="note bad mb">
		<b>{t('nodeovi.priprema.failed')}</b>
		{t('node.pripremaNijeUspjela', { korak: node.provisioningStep ?? '?' })}
		{#if canCluster(session.me, 'node.manage')}
			<div class="btns in">
				<Btn variant="dark" disabled={busy || viewingAs(session.me)} onclick={resume}>{t('node.nastaviPripremu')}</Btn>
			</div>
		{/if}
	</div>
{:else if node.provisioning === 'running'}
	<div class="note info mb">{t('node.pripremaTraje')}</div>
{/if}
{#if error}<div class="note bad mb" role="alert">{error}</div>{/if}
{#each wg as w, i (i)}
	<div class="note mb">{t('node.wgUpozorenje', { poruka: w.message })}</div>
{/each}
{#if now?.state === 'no-collector'}
	<div class="note mb" role="status">
		{t('node.bezKolektora')}
		{#if canCluster(session.me, 'node.manage')}
			<div class="btns in">
				<Btn variant="dark" disabled={installing || viewingAs(session.me)} onclick={reinstall}
					>{t('node.ponoviInstalaciju')}</Btn
				>
			</div>
		{/if}
	</div>
{:else if now?.state === 'stale'}
	<div class="note info mb" role="status">{t('node.zastarjelo')}</div>
{:else if now?.state === 'unreachable'}
	<div class="note bad mb" role="status">{t('node.nedostupan')}</div>
{/if}

<div class="sh mb">
	<div class="chassis" data-testid="rack">
		<div class="ear"></div>
		<div class="cid">
			<b>{node.name}</b>
			<span>{node.address}{#if node.wgIp}{` · wg ${node.wgIp}`}{/if}</span>
			<span>{node.origin === 'spaas' ? t('node.porijekloSpaas') : t('node.porijekloPreuzet')}{node.edge ? ' · edge' : ''}</span>
			<div class="leds">
				<Led state={node.provisioning === 'failed' ? 'err' : 'ok'} title={t('node.ledPriprema')} />
				<Led
					state={handshake === undefined ? 'off' : wg.length ? 'err' : 'ok'}
					title={t('nodeovi.stupac.handshake')}
				/>
				<Led
					state={node.profileState === 'drift' ? 'drift' : node.profileState === 'in-sync' ? 'ok' : 'off'}
					title={t('nodeovi.stupac.profil')}
				/>
				<Led state={(node.updates?.security ?? 0) > 0 || node.updates?.rebootRequired ? 'warn' : node.updates ? 'ok' : 'off'} title={t('nodeovi.stupac.azuriranja')} />
				<Led state={modeState} title={t(`nacinRada.led.${modeState}`)} testid="mode-led" />
			</div>
		</div>
		{#if now && (now.cpu != null || now.mem != null || now.disk != null)}
			<div class="rd" data-testid="rack-cpu">
				<small>{rackCpuLabel(node.hw?.cores)}</small>
				<span class="v">{now.cpu == null ? '–' : Math.round(now.cpu)}<em>%</em></span>
				<Sparkline values={lastHour(metrics?.series?.cpu)} height={34} tone={hot(now.cpu, th.cpu) ? 'hot' : 'ink'} />
				{#if now.cpu != null}<Meter value={now.cpu} hot={th.cpu} large title={fmtPct(now.cpu)} />{/if}
			</div>
			<div class="rd" data-testid="rack-ram">
				<small>{t('node.rackRam', { n: metrics?.memTotal ? num1(metrics.memTotal / G) : gb(total, 0) })}</small>
				<span class="v"
					>{now.mem != null && metrics?.memTotal ? num1((metrics.memTotal * now.mem) / 100 / G) : '–'}<em>G</em></span
				>
				<Sparkline values={lastHour(metrics?.series?.mem)} height={34} tone={hot(now.mem, th.mem) ? 'hot' : 'ink'} />
				{#if now.mem != null}<Meter value={now.mem} hot={th.mem} large title={fmtPct(now.mem)} />{/if}
			</div>
			<div class="rd" data-testid="rack-disk">
				<small
					>{t('node.rackDisk', {
						n: fullest ? num1(fsSize(fullest) / G) : (node.hw?.diskGb ?? '?')
					})}</small
				>
				<span class="v">{fullest ? num1(fullest.used / G) : '–'}<em>G</em></span>
				<Sparkline values={lastHour(metrics?.series?.disk)} height={34} tone={hot(now.disk, th.disk) ? 'hot' : 'ink'} />
				{#if now.disk != null}<Meter value={now.disk} hot={th.disk} large title={fmtPct(now.disk)} />{/if}
				{#if fullest}<small class="sub">{fullest.mount}</small>{/if}
			</div>
		{:else}
			<div class="rd">
				<small>CPU</small>
				<span class="v">{node.hw?.cores ?? '?'}<em>{t('node.jezgreJed')}</em></span>
			</div>
			<div class="rd">
				<small>RAM</small>
				<span class="v">{used !== null ? gb(used) : '?'}<em>/ {gb(total, 0)} G</em></span>
				{#if used !== null && total}<Meter value={used} max={total} large />{/if}
				<small class="sub">{used !== null ? t('node.ramSlobodno', { slobodno: gb(node.memAvailableMb), ukupno: gb(total, 0) }) : t('node.ramNepoznat')}</small>
			</div>
			<div class="rd">
				<small>{t('node.diskNaslov')}</small>
				<span class="v">{node.hw?.diskGb ?? '?'}<em>G</em></span>
				<small class="sub">{node.basePath ?? session.status?.basePath ?? '/apps'}</small>
			</div>
		{/if}
		<div class="ear"></div>
	</div>
</div>

{#if now && now.state !== 'no-collector'}<NodeMetrics view={metrics} />{/if}

<div class="g2 mb">
	<Panel legend={t('node.podaci')}>
		<dl class="dl2">
			<dt>{t('node.adresa')}</dt>
			<dd>{node.sshUser ?? 'root'}@{node.address}:{node.sshPort ?? 22}</dd>
			<dt>{t('node.wgIp')}</dt>
			<dd>{node.wgIp ?? t('node.nema')}</dd>
			<dt>{t('node.putanja')}</dt>
			<dd>{node.basePath ?? session.status?.basePath ?? '/apps'}</dd>
			<dt>{t('node.oznake')}</dt>
			<dd class="chips">{#each labelChips(node.labels) as l (l)}<Chip variant="ghost">{l}</Chip>{:else}<span class="mu">{t('node.nema')}</span>{/each}</dd>
			{#if metrics && (metrics.rxBps != null || metrics.txBps != null)}
				<dt>{t('node.mreza')}</dt>
				<dd>{t('node.mrezaVrijednost', { rx: fmtBytes(metrics.rxBps), tx: fmtBytes(metrics.txBps) })}</dd>
			{/if}
			<dt>{t('node.profili')}</dt>
			<dd class="chips">
				<Chip variant="dark">base</Chip>{#if node.edge}<Chip variant="dark">edge</Chip>{/if}{#each node.profiles ?? [] as p (p)}<Chip>{p}</Chip>{/each}
			</dd>
		</dl>
	</Panel>
	<Panel legend={t('node.paznja')} sub={String(other.length + wg.length)}>
		{#each [...wg, ...other] as i, k (k)}
			<div class="att"><Led state={sevLed[i.severity as keyof typeof sevLed] ?? 'off'} /><span>{i.message}</span><span></span></div>
		{:else}
			<p class="mu">{t('node.bezPaznje')}</p>
		{/each}
	</Panel>
</div>

<Panel legend={t('node.servisiNaNodeu')} sub={String(services.length)}>
	{#if services.length === 0}
		<p class="empty">{t('node.nemaServisa')}</p>
	{:else}
		<table class="tight">
			<thead>
				<tr>
					<th></th>
					<th>{t('servisi.ime')}</th>
					<th>{t('servisi.domena')}</th>
					<th>{t('servisi.kontejneri')}</th>
					<th>{t('node.stupacCpu')}</th>
					<th>{t('node.stupacRam')}</th>
					<th>{t('node.stupacData')}</th>
					<th>{t('node.stupacBackup')}</th>
					<th>{t('servisi.stanje')}</th>
				</tr>
			</thead>
			<tbody>
				{#each services as s (s.name)}
					{@const u = usage.get(s.name)}
					{@const age = ageMinutes(u?.duTs)}
					<tr class="click" onclick={() => goto(`/services/${s.name}`)}>
						<td><Led state={stateLed[s.state] ?? 'off'} /></td>
						<td><a href="/services/{s.name}">{s.name}</a>{#if s.adoption && s.adoption !== 'managed'} <Chip variant="ghost">{t('nodeovi.preuzet')}</Chip>{/if}</td>
						<td class="mu">{s.domain ?? t('servisi.bezDomene')}</td>
						<td class="mu">{s.containers.map((c) => c.name).join(', ')}</td>
						<td>{#if u}<UsageMeter value={u.cpu} limit={u.cpuLimit} kind="cpu" />{:else}<span class="mu">–</span>{/if}</td>
						<td>{#if u}<UsageMeter value={u.mem} limit={u.memLimit} kind="mem" />{:else}<span class="mu">–</span>{/if}</td>
						<td
							data-testid="svc-data"
							class:du-stale={age != null && age > DU_STALE_MIN}
							title={age == null
								? undefined
								: age > DU_STALE_MIN
									? t('node.duKasni', { n: Math.round(age / 60) })
									: t('servisMetrike.izmjerenoPrije', { n: age })}
							>{u?.dataBytes != null ? fmtBytes(u.dataBytes) : '–'}{#if age != null && age > DU_STALE_MIN}
								<span class="stale-mark" aria-label={t('node.duKasni', { n: Math.round(age / 60) })}>!</span>{/if}</td
						>
						<td data-testid="svc-backup">{u?.backupBytes != null ? fmtBytes(u.backupBytes) : '–'}</td>
						<td>
							<Chip variant={s.state === 'ok' ? 'ok' : s.state === 'drift' ? 'drift' : 'dark'}>{t(`stanje.${s.state}`)}</Chip>
							{#each s.attention ?? [] as a, k (k)}<div class="mu small">{a.message}</div>{/each}
						</td>
					</tr>
				{/each}
			</tbody>
		</table>
	{/if}
</Panel>

<style>
	.mb {
		margin-bottom: 22px;
	}

	.btns.in {
		margin-top: 10px;
	}

	.chassis {
		display: grid;
		grid-template-columns: 22px 260px repeat(3, 1fr) 22px;
		background: linear-gradient(#f7f8f9, #eceff2);
		border: 2px solid var(--ink);
	}

	.ear {
		display: flex;
		flex-direction: column;
		justify-content: space-between;
		align-items: center;
		padding: 10px 0;
		background: #d3d8dd;
		border-inline-end: 1px solid var(--soft);
	}

	.ear:last-child {
		border-inline-end: 0;
		border-inline-start: 1px solid var(--soft);
	}

	.ear::before,
	.ear::after {
		content: '';
		width: 8px;
		height: 8px;
		border-radius: 50%;
		background: #9aa3ad;
		box-shadow: inset 0 1px 1px rgb(0 0 0 / 0.35);
	}

	.cid {
		padding: 14px 16px;
		border-inline-end: 1px solid var(--soft);
	}

	.cid b {
		display: block;
		font: 600 30px/1 var(--cond);
		margin-bottom: 6px;
	}

	.cid span {
		display: block;
		font-size: 12px;
		color: var(--mu);
	}

	.leds {
		display: flex;
		gap: 6px;
		margin-top: 10px;
	}

	.rd {
		padding: 12px 18px 14px;
		border-inline-end: 1px solid var(--soft);
		display: grid;
		align-content: start;
		gap: 6px;
	}

	.rd:nth-last-child(2) {
		border-inline-end: 0;
	}

	.rd small {
		color: var(--mu);
		font-size: 12.5px;
	}

	.rd .sub {
		font-size: 11.5px;
	}

	.v {
		font: 600 40px/1 var(--cond);
	}

	.v em {
		font-style: normal;
		font-size: 17px;
		color: var(--mu);
		margin-inline-start: 4px;
	}

	.dl2 {
		display: grid;
		grid-template-columns: 130px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
	}

	.dl2 dt {
		color: var(--mu);
	}

	.chips {
		display: flex;
		gap: 5px;
		flex-wrap: wrap;
	}

	.small {
		font-size: 11.5px;
	}

	.du-stale {
		color: var(--or2);
	}

	.stale-mark {
		font-weight: 700;
		margin-inline-start: 4px;
	}
</style>
