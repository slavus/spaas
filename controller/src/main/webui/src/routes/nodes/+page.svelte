<script lang="ts">
	import { goto } from '$app/navigation';
	import { canCluster, viewingAs } from '#lib/access.ts';
	import { api, describe, NODE_MODES, type Handshakes, type Issue, type NodeMode, type NodeSummary } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { poll } from '#lib/live.svelte.ts';
	import { DEFAULT_THRESHOLDS, fmtPct, type NodeMetricsAll } from '#lib/metrics.ts';
	import {
		filterNodes,
		gb,
		handshakeAge,
		handshakeStale,
		labelChips,
		labelOptions,
		modeLed,
		nodeLed,
		nodeMode,
		osLabel,
		sortNodes,
		stableOrder,
		totals,
		visibleRange,
		type SortKey
	} from '#lib/nodes/nodes.ts';
	import RollingUpdate from '#lib/nodes/RollingUpdate.svelte';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Meter from '#lib/ui/Meter.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	/** Iznad ovoliko redaka popis se virtualizira (crtaju se samo vidljivi retci). */
	const VIRTUAL_FROM = 60;
	const ROW = 52;

	let nodes = $state<NodeSummary[] | null>(null);
	let issues = $state<Record<string, Issue[]>>({});
	let handshakes = $state<Handshakes | null>(null);
	let error = $state<string | null>(null);
	let q = $state('');
	let label = $state('');
	let mode = $state<NodeMode | ''>('');
	/** trenutak zadnjeg učitavanja popisa (ms, i u osvježavanju svakih 15 s): LED načina prema zadnjem pushu tada */
	let loadedAt = $state(0);
	let sort = $state<SortKey>('load');
	/** opterećenje iz metrika (popis ne čeka na njih); osvježava se svakih 15 s */
	let metrics = $state<NodeMetricsAll | null>(null);
	let rolling = $state(false);
	let scrollTop = $state(0);
	let viewport = $state(600);

	const labels = $derived(labelOptions(nodes ?? []));
	const loads = $derived(metrics?.nodes ?? {});
	const ths = $derived(metrics?.thresholds ?? {});
	/** pokazivač nad tablicom: osvježene metrike ne premještaju retke (sortiranje, filter i izlaz ih ponovno slažu) */
	let hovering = $state(false);
	let order: string[] = [];
	let orderKey = '';
	const shown = $derived.by(() => {
		const sorted = sortNodes(filterNodes(nodes ?? [], { q, label, mode }), sort, issues, loads);
		const key = `${sort}|${q}|${label}|${mode}`;
		const out = stableOrder(order, sorted, hovering && key === orderKey);
		order = out.map((n) => n.name);
		orderKey = key;
		return out;
	});
	const sum = $derived(totals(nodes ?? []));
	const virtual = $derived(shown.length > VIRTUAL_FROM);
	const range = $derived(virtual ? visibleRange(scrollTop, viewport, ROW, shown.length) : { start: 0, end: shown.length });
	const withUpdates = $derived((nodes ?? []).filter((n) => (n.updates?.available ?? 0) > 0).map((n) => n.name));

	$effect(() => {
		load();
	});

	$effect(() =>
		poll(async () => {
			// popis (način rada i zadnji push agenta) i metrike; LED načina se računa prema trenutku osvježavanja
			const [m, ns] = await Promise.all([api.metricsNodes().catch(() => null), api.nodes().catch(() => null)]);
			// bez metrika popis ostaje kakav je (stupci pokazuju crticu)
			if (m) metrics = m;
			if (ns) {
				nodes = ns;
				loadedAt = Date.now();
			}
		}, 15_000)
	);

	async function load() {
		error = null;
		try {
			// tri zahtjeva za cijeli popis, bez zahtjeva po nodeu; pažnja i handshake čitaju edge iz keša
			const [ns, att, hs] = await Promise.all([
				api.nodes(),
				api.attention().catch(() => ({}) as Record<string, Issue[]>),
				api.handshakes().catch(() => null)
			]);
			nodes = ns;
			loadedAt = Date.now();
			issues = att;
			handshakes = hs;
		} catch (e) {
			error = describe(e);
		}
	}

	let installingAll = $state(false);

	/** ponovna instalacija spaas-node na svim nodeovima kao jedan posao; otvara se stranica posla */
	async function installAll() {
		installingAll = true;
		error = null;
		try {
			const r = await api.installAllNodes();
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			installingAll = false;
		}
	}

	function onscroll(e: Event) {
		scrollTop = (e.currentTarget as HTMLElement).scrollTop;
	}

	function hs(n: NodeSummary): { text: string; bad: boolean } | null {
		if (n.edge || !handshakes) return null;
		if (handshakes.error) return { text: t('nodeovi.hsGreska'), bad: true };
		if (!(n.name in handshakes.ages)) return null;
		const age = handshakes.ages[n.name];
		return { text: handshakeAge(age), bad: handshakeStale(age) };
	}
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('nodeovi.mrvice', { ime: session.status?.cluster ?? '' })}</div>
		<h1>{t('nodeovi.naslov')}</h1>
	</div>
	{#if nodes}
		<div class="meta">
			<b>{nodes.length}</b>
			{t('nodeovi.jedNodeova')},
			<b>{sum.cores}</b>
			{t('nodeovi.jedJezgri')},
			<b>{sum.memGb} G</b>
			{t('nodeovi.jedRam')}
		</div>
	{/if}
	<span class="sp"></span>
	<div class="btns">
		{#if canCluster(session.me, 'node.manage')}
			<Btn disabled={!nodes || nodes.length === 0 || viewingAs(session.me)} onclick={() => (rolling = true)}
				>{t('nodeovi.azurirajOs')}</Btn
			>
			<Btn
				disabled={!nodes || nodes.length === 0 || viewingAs(session.me) || installingAll}
				onclick={installAll}>{t('nodeovi.instalirajSve')}</Btn
			>
			<Btn variant="dark" href="/nodes/add" disabled={viewingAs(session.me)}>{t('nodeovi.dodaj')}</Btn>
		{/if}
	</div>
</div>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{:else if nodes}
	<Panel legend={t('nodeovi.svi')} sub={t('nodeovi.prikazano', { n: shown.length, ukupno: nodes.length })}>
		<div class="fbar">
			<select aria-label={t('nodeovi.filterOznaka')} bind:value={label}>
				<option value="">{t('nodeovi.sveOznake')}</option>
				{#each labels as l (l)}<option value={l}>{l}</option>{/each}
			</select>
			<select aria-label={t('nacinRada.filter')} bind:value={mode}>
				<option value="">{t('nacinRada.sviNacini')}</option>
				{#each NODE_MODES as m (m)}<option value={m}>{t(`nacinRada.${m}`)}</option>{/each}
			</select>
			<select aria-label={t('nodeovi.sortiraj')} bind:value={sort}>
				{#each ['load', 'name', 'free', 'attention', 'updates'] as k (k)}<option value={k}>{t(`nodeovi.sort.${k}`)}</option>{/each}
			</select>
			<input type="text" spellcheck="false" placeholder={t('nodeovi.trazi')} aria-label={t('nodeovi.trazi')} bind:value={q} />
		</div>
		{#if nodes.length === 0}
			<p class="empty">{t('nodeovi.prazno')}</p>
		{:else if shown.length === 0}
			<p class="empty">{t('nodeovi.nemaRezultata')}</p>
		{:else}
			<div
				class="vwrap"
				class:virtual
				bind:clientHeight={viewport}
				onscroll={virtual ? onscroll : undefined}
				onpointerenter={() => (hovering = true)}
				onpointerleave={() => (hovering = false)}
				role="presentation"
			>
				<table>
					<thead>
						<tr>
							<th class="c-led"><span class="sr">{t('nodeovi.stupac.stanje')}</span></th>
							<th>{t('nodeovi.stupac.node')}</th>
							<th>{t('nodeovi.stupac.oznake')}</th>
							<th>{t('nodeovi.stupac.wg')}</th>
							<th>{t('nacinRada.stupac')}</th>
							<th class="c-m">{t('nodeovi.stupac.cpu')}</th>
							<th class="c-m">{t('nodeovi.stupac.ramPct')}</th>
							<th class="c-m">{t('nodeovi.stupac.disk')}</th>
							<th>{t('nodeovi.stupac.servisi')}</th>
							<th>{t('nodeovi.stupac.os')}</th>
							<th>{t('nodeovi.stupac.azuriranja')}</th>
							<th>{t('nodeovi.stupac.profil')}</th>
							<th>{t('nodeovi.stupac.handshake')}</th>
						</tr>
					</thead>
					<tbody>
						{#if range.start > 0}<tr class="spacer" style:height="{range.start * ROW}px"><td colspan="13"></td></tr>{/if}
						{#each shown.slice(range.start, range.end) as n (n.name)}
							{@const h = hs(n)}
							{@const m = modeLed(nodeMode(n), n.agentLastPush, loadedAt)}
							{@const th = ths[n.name] ?? DEFAULT_THRESHOLDS}
							{@const used = n.memTotalMb != null && n.memAvailableMb != null ? n.memTotalMb - n.memAvailableMb : null}
							<tr class="click" onclick={() => goto(`/nodes/${n.name}`)}>
								<td><Led state={nodeLed(n, issues[n.name], loads[n.name], ths[n.name])} title={(issues[n.name] ?? []).map((i) => i.message).join('; ')} /></td>
								<td class="nm">
									<a href="/nodes/{n.name}"><b>{n.name}</b></a>
									{#if n.edge}<Chip variant="ghost">edge</Chip>{/if}
									{#if n.schedulable === false}<Chip variant="drift">{t('smjestaj.iskljucen')}</Chip>{/if}
									{#if n.busy}<Chip variant="primary">{t('nodeovi.zauzet', { op: n.busy })}</Chip>{/if}
									{#if n.provisioning}<Chip variant={n.provisioning === 'failed' ? 'dark' : 'primary'}
											>{t(`nodeovi.priprema.${n.provisioning}`)}</Chip
										>{/if}
									<div class="ip">{n.address}</div>
								</td>
								<td><span class="lbl">{#each labelChips(n.labels) as l (l)}<i>{l}</i>{/each}</span></td>
								<td class="mu mono">{n.wgIp ?? '—'}</td>
								<td class="small mode">
									<Led state={m} title={t(`nacinRada.led.${m}`)} testid="mode-led" />
									{t(`nacinRada.${nodeMode(n)}`)}
								</td>
								{#each [[loads[n.name]?.cpu, th.cpu], [loads[n.name]?.mem, th.mem], [loads[n.name]?.disk, th.disk]] as [v, lim], k (k)}
									<td data-testid="load-{k}">
										{#if v == null}<span class="mu">–</span>{:else}
											<div class="mrow" class:hot={v > (lim ?? 75)}>
												<Meter value={v} hot={lim ?? 75} title={fmtPct(v)} /><b>{fmtPct(v)}</b>
											</div>
										{/if}
										{#if k === 1 && used !== null && n.memTotalMb}
											<small class="ramg">{t('nodeovi.ramVrijednost', { used: gb(used), total: gb(n.memTotalMb, 0) })}</small>
										{/if}
									</td>
								{/each}
								<td>{n.services.length || ''}{#if !n.services.length}<span class="mu">0</span>{/if}</td>
								<td class="mu small">{osLabel(n) ?? '—'}</td>
								<td class="small">
									{#if !n.updates}<span class="mu">{t('nodeovi.nijeProvjereno')}</span>
									{:else if n.updates.available === 0}<span class="mu">{t('nodeovi.azurno')}</span>
									{:else}{n.updates.available}{#if n.updates.security}{' '}<span class="sec"
												>{t('nodeovi.sig', { n: n.updates.security })}</span
											>{/if}{/if}
									{#if n.updates?.rebootRequired}<Chip variant="drift">{t('nodeovi.restart')}</Chip>{/if}
								</td>
								<td class="small" class:bad-t={n.profileState === 'drift'} class:mu={n.profileState !== 'drift'}>
									{t(`nodeovi.profilStanje.${n.profileState ?? 'unknown'}`)}
								</td>
								<td class="small" class:bad-t={h?.bad} class:mu={!h?.bad}>{h?.text ?? '—'}</td>
							</tr>
						{/each}
						{#if range.end < shown.length}<tr class="spacer" style:height="{(shown.length - range.end) * ROW}px"><td colspan="13"></td></tr>{/if}
					</tbody>
				</table>
			</div>
		{/if}
	</Panel>
{:else}
	<p class="mu">{t('node.ucitavam')}</p>
{/if}

{#if rolling && nodes}
	<RollingUpdate {nodes} selected={withUpdates} mode="rolling" onclose={() => (rolling = false)} />
{/if}

<style>
	.fbar {
		display: flex;
		gap: 10px;
		margin-bottom: 12px;
		align-items: center;
		flex-wrap: wrap;
	}

	.fbar select,
	.fbar input {
		width: auto;
		padding-block: 4px;
		padding-inline: 9px 28px;
		font-size: 12.5px;
		border-width: 1.5px;
	}

	.fbar input {
		padding-inline-end: 9px;
		min-width: 240px;
		margin-inline-start: auto;
	}

	.vwrap.virtual {
		max-height: 72vh;
		overflow: auto;
	}

	.vwrap.virtual thead th {
		position: sticky;
		top: 0;
		background: var(--white);
		z-index: 1;
	}

	/* stalna visina retka: virtualizirani popis računa razmak iz nje */
	tbody tr:not(.spacer) td {
		height: 52px;
		padding-top: 0;
		padding-bottom: 0;
		white-space: nowrap;
	}

	.spacer td {
		padding: 0;
		border: 0;
	}

	.c-led {
		width: 24px;
	}

	.c-m {
		width: 130px;
	}

	.mrow {
		display: grid;
		grid-template-columns: 1fr 46px;
		gap: 6px;
		align-items: center;
	}

	.mrow b {
		font-weight: 500;
		text-align: end;
		font-size: 12px;
	}

	.mrow.hot b {
		color: var(--or2);
	}

	.ramg {
		display: block;
		font-size: 10.5px;
		color: var(--mu);
		line-height: 1.2;
	}

	.nm {
		white-space: nowrap;
	}

	.nm b {
		font-weight: 600;
	}

	.nm :global(.chip) {
		margin-inline-start: 6px;
	}

	.ip {
		font-size: 11.5px;
		color: var(--mu);
	}

	.lbl {
		display: flex;
		gap: 4px;
		flex-wrap: wrap;
		max-height: 40px;
		max-width: 220px;
		overflow: hidden;
	}

	.lbl i {
		font-style: normal;
		font-size: 11px;
		border: 1px solid var(--soft);
		padding: 0 5px;
		color: var(--mu);
		background: #fff;
		white-space: nowrap;
	}

	.mono {
		font-size: 12px;
	}

	.mode :global(.led) {
		margin-inline-end: 6px;
	}

	.small {
		font-size: 12.5px;
	}

	.sec {
		color: var(--or2);
	}

	td :global(.chip.drift) {
		margin-inline-start: 4px;
	}

	.sr {
		position: absolute;
		width: 1px;
		height: 1px;
		overflow: hidden;
		clip: rect(0 0 0 0);
	}
</style>
