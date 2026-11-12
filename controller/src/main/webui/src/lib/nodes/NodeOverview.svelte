<script lang="ts">
	import { goto } from '$app/navigation';
	import { canCluster, viewingAs } from '../access';
	import { api, describe, type Issue, type NodeSummary, type ServiceSummary } from '../api';
	import { session } from '../session.svelte.ts';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Led from '../ui/Led.svelte';
	import Meter from '../ui/Meter.svelte';
	import Panel from '../ui/Panel.svelte';
	import { gb, labelChips } from './nodes';

	/**
	 * Pregled noda (bez metrika, koje dolaze s nadzorom): upozorenja (WG handshake s uputom), kućište s jezgrama,
	 * RAM-om i diskom te servisi na nodeu sa stanjem.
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

<div class="sh mb">
	<div class="chassis">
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
			</div>
		</div>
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
			<small class="sub">{node.basePath ?? '/services'}</small>
		</div>
		<div class="ear"></div>
	</div>
</div>

<div class="g2 mb">
	<Panel legend={t('node.podaci')}>
		<dl class="dl2">
			<dt>{t('node.adresa')}</dt>
			<dd>{node.sshUser ?? 'root'}@{node.address}:{node.sshPort ?? 22}</dd>
			<dt>{t('node.wgIp')}</dt>
			<dd>{node.wgIp ?? t('node.nema')}</dd>
			<dt>{t('node.putanja')}</dt>
			<dd>{node.basePath ?? '/services'}</dd>
			<dt>{t('node.oznake')}</dt>
			<dd class="chips">{#each labelChips(node.labels) as l (l)}<Chip variant="ghost">{l}</Chip>{:else}<span class="mu">{t('node.nema')}</span>{/each}</dd>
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
					<th>{t('servisi.stanje')}</th>
				</tr>
			</thead>
			<tbody>
				{#each services as s (s.name)}
					<tr class="click" onclick={() => goto(`/services/${s.name}`)}>
						<td><Led state={stateLed[s.state] ?? 'off'} /></td>
						<td><a href="/services/{s.name}">{s.name}</a>{#if s.adoption && s.adoption !== 'managed'} <Chip variant="ghost">{t('nodeovi.preuzet')}</Chip>{/if}</td>
						<td class="mu">{s.domain ?? t('servisi.bezDomene')}</td>
						<td class="mu">{s.containers.map((c) => c.name).join(', ')}</td>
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
		border-right: 1px solid var(--soft);
	}

	.ear:last-child {
		border-right: 0;
		border-left: 1px solid var(--soft);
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
		border-right: 1px solid var(--soft);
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
		border-right: 1px solid var(--soft);
		display: grid;
		align-content: start;
		gap: 6px;
	}

	.rd:nth-last-child(2) {
		border-right: 0;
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
		margin-left: 4px;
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
</style>
