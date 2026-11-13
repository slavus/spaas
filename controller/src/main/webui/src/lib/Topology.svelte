<script lang="ts">
	import type { NodeSummary, ServiceSummary } from '#lib/api.ts';
	import { canCluster } from '#lib/access.ts';
	import { t, tParts } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import {
		baseCert,
		DEFAULT_THRESHOLDS,
		fmtPct,
		fmtRate,
		type AttentionItem,
		type NodeLoad,
		type Thresholds
	} from '#lib/metrics.ts';
	import { layout, needsAttention, nodeAlert, role, type Filter } from '#lib/topology.ts';

	interface Props {
		nodes: NodeSummary[];
		services: ServiceSummary[];
		baseDomain: string | null;
		network?: string;
		/** zadnje opterećenje po nodeu (`/api/metrics/overview`); bez njega nema mini traka */
		load?: Record<string, NodeLoad>;
		/** stavke pažnje (okvir noda i filter „treba pažnju“) */
		attention?: AttentionItem[];
		/** ukupno zahtjeva u sekundi (na žici internet → Caddy) */
		rps?: number | null;
		/** dani do isteka certifikata po domeni */
		certDays?: Record<string, number>;
		/** pragovi po nodeu (mini trake narančaste iznad praga) */
		thresholds?: Record<string, Thresholds>;
		/** način mreže klastera (`wireguard`, `swarm`) za podnožje; null dok nije poznat */
		mode?: string | null;
		/** runtime kontejnera (`docker`) za podnožje */
		runtime?: string | null;
	}

	let {
		nodes,
		services,
		baseDomain,
		network = 'wg0',
		load = {},
		attention = [],
		rps = null,
		certDays = {},
		thresholds = {},
		mode = null,
		runtime = null
	}: Props = $props();

	const alerts = $derived(
		Object.fromEntries(nodes.map((n) => [n.name, nodeAlert(load[n.name], attention, n.name)] as const))
	);
	const alerted = $derived(new Set(Object.entries(alerts).filter(([, a]) => a).map(([n]) => n)));
	const cert = $derived(baseCert(certDays, baseDomain));

	let filter = $state<Filter>('all');
	let showEmpty = $state(false);

	const view = $derived(layout(nodes, services, filter, alerted));
	const edge = $derived(nodes.find((n) => n.edge));
	/** podnožje: samo poznati dijelovi (bez `node.view` nema edgea, mreža se možda još učitava) */
	const footParts = $derived(
		[
			{ key: 'topologijaPodnozje.mreza', v: mode },
			{ key: 'topologijaPodnozje.runtime', v: runtime },
			{ key: 'topologijaPodnozje.edge', v: edge?.name }
		].filter((p): p is { key: string; v: string } => !!p.v)
	);
	const routes = $derived(services.filter((s) => s.domain).length);
	const rows = $derived.by(() => {
		const out: (typeof view.used)[] = [];
		for (let i = 0; i < view.used.length; i += 4) out.push(view.used.slice(i, i + 4));
		return out;
	});

	function svcClass(s: ServiceSummary): string {
		if (s.state === 'drift') return 'warn';
		if (needsAttention(s)) return 'err';
		if (s.adoption === 'unmanaged') return 'adopted';
		return '';
	}
</script>

<div class="tp-ctl">
	<div class="radio" role="radiogroup" aria-label={t('topologija.filter')}>
		{#each [['all', 'topologija.svi'], ['exposed', 'topologija.izlozeni'], ['attention', 'topologija.pazi']] as [k, l] (k)}
			<label>
				<input type="radio" name="tpf" value={k} bind:group={filter} />
				<span>{t(l)}</span>
			</label>
		{/each}
	</div>
	<label class="check">
		<input type="checkbox" bind:checked={showEmpty} />
		{t('topologija.prazni', { n: view.empty.length })}
	</label>
</div>

<div class="tp" data-testid="topology">
	<div class="tp-top">
		<div class="tp-box"><b>{t('topologija.internet')}</b><small>:443</small></div>
		<div class="tp-wire-wrap">
			{#if rps != null}<span class="tp-rps" data-testid="tp-wire-rps">{t('topologija.rps', { v: fmtRate(rps) })}</span>{/if}
			<div class="tp-wire"></div>
		</div>
		<div class="tp-box tp-caddy">
			<b>caddy {t('topologija.na')} {edge?.name ?? '?'}</b>
			<small>*.{baseDomain ?? '…'}, {t('topologija.ruta', { n: routes })}</small>
			{#if cert}<small class:soon={cert.days < 14} class:expired={cert.days < 0} data-testid="tp-cert"
					>{cert.days < 0
						? t('topologija.certIstekao', { domena: cert.domain, n: -cert.days })
						: t('topologija.cert', { domena: cert.domain, n: cert.days })}</small
				>{/if}
		</div>
		<span class="tp-lbl">{t('topologija.mreza', { mreza: network, n: view.used.length })}</span>
	</div>

	<div class="tp-rows">
		{#each rows as row, i (i)}
			<div class="tp-row">
				{#each row as v (v.node.name)}
					{@const l = load[v.node.name]}
					{@const th = thresholds[v.node.name] ?? DEFAULT_THRESHOLDS}
					<div
						class="tp-node {alerts[v.node.name] ?? ''}"
						data-testid="tp-node-{v.node.name}"
					>
						<a class="tp-nh" href="/nodes/{v.node.name}">
							<b>{v.node.name}{#if v.node.edge}<span class="edge">&nbsp;◆ edge</span>{/if}</b>
							<span>{v.node.address}</span>
						</a>
						{#if l}
							<div class="tp-mm">
								{#each [['cpu', 'topologija.miniCpu', l.cpu, th.cpu], ['mem', 'topologija.miniRam', l.mem, th.mem]] as const as [k, key, val, lim] (k)}
									<span
										class="mbar"
										class:hot={val != null && val > lim}
										role="img"
										aria-label={t(key, { v: fmtPct(val) })}
										title={t(key, { v: fmtPct(val) })}
										><i style:width="{Math.max(0, Math.min(100, val ?? 0))}%"></i></span
									>
								{/each}
							</div>
						{/if}
						<div class="tp-svcs">
							{#each v.services as s (s.name)}
								<a
									class="tp-svc {svcClass(s)}"
									href="/services/{s.name}"
									title="{s.name}: {s.containers.map((c) => c.name + ' ' + c.image).join(', ')}"
								>
									<div class="tp-sh">
										<span class="led {needsAttention(s) ? (s.state === 'drift' ? 'y' : 'o') : 'g'}"></span>
										<b>{s.name}</b>
										{#if s.domain}<small>{s.domain}</small>{:else}<small class="int">{t('topologija.interni')}</small>{/if}
									</div>
									<div class="tp-ctrs">
										{#each s.containers as c (c.name)}
											<span class="tp-c {role(c, s.exposed)}" class:exp={!!s.domain && c.name === s.exposed}>{c.name}</span>
										{/each}
									</div>
								</a>
							{/each}
						</div>
					</div>
				{/each}
			</div>
		{/each}
		{#if showEmpty && view.empty.length}
			<div class="tp-row">
				{#each view.empty as n (n.name)}
					<div class="tp-node">
						<a class="tp-nh" href="/nodes/{n.name}"><b>{n.name}</b><span>{n.address}</span></a>
						<div class="tp-mini">{t('topologija.prazan')}</div>
					</div>
				{/each}
			</div>
		{/if}
		{#if view.used.length === 0 && !(showEmpty && view.empty.length)}
			<div class="tp-none">{t('topologija.nista')}</div>
		{/if}
	</div>

	{#if !showEmpty && view.empty.length}
		<div class="tp-empty">
			{t('topologija.bezServisa')}
			{#each view.empty as n (n.name)}<a href="/nodes/{n.name}">{n.name}</a>{/each}
		</div>
	{/if}

	<div class="tp-leg">
		<span><span class="tp-c app">app</span> {t('topologija.uloge.app')}</span>
		<span><span class="tp-c db">db</span> {t('topologija.uloge.db')}</span>
		<span><span class="tp-c cache">cache</span> {t('topologija.uloge.cache')}</span>
		<span><span class="tp-c worker">worker</span> {t('topologija.uloge.worker')}</span>
		<span><span class="tp-c app exp">x</span> {t('topologija.uloge.izlozen')}</span>
		<span>{t('topologija.okviri')}</span>
	</div>
</div>

<div class="tp-foot" data-testid="tp-foot">
	<span
		>{#each footParts as part, j (part.key)}{#if j > 0}{t('topologijaPodnozje.razdjelnik')}{/if}{#each tParts(part.key, { v: part.v }) as p, i (i)}{#if p.param}<b
						><bdi>{p.text}</bdi></b
					>{:else}{p.text}{/if}{/each}{/each}</span
	>
	{#if canCluster(session.me, 'cluster.settings')}
		<a class="u" href="/settings/cluster#mreza">{t('topologijaPodnozje.uredi')}</a>
	{/if}
</div>

<style>
	.tp-ctl {
		display: flex;
		gap: 16px;
		margin-bottom: 12px;
		font-size: 12.5px;
		align-items: center;
		flex-wrap: wrap;
	}
	.radio {
		display: inline-flex;
		border: 2px solid var(--ink);
	}
	.radio label {
		cursor: pointer;
	}
	.radio input {
		position: absolute;
		opacity: 0;
		pointer-events: none;
	}
	.radio span {
		display: inline-block;
		padding: 4px 10px;
	}
	.radio input:checked + span {
		background: var(--ink);
		color: var(--white);
	}
	.radio input:focus-visible + span {
		outline: 2px solid var(--or);
		outline-offset: -4px;
	}
	.check {
		display: inline-flex;
		gap: 6px;
		align-items: center;
		cursor: pointer;
	}
	.tp {
		background: var(--scr);
		color: var(--scrtx);
		border: 2px solid var(--ink);
		padding: 18px 20px 20px;
		background-image:
			linear-gradient(rgba(127, 180, 255, 0.05) 1px, transparent 1px),
			linear-gradient(90deg, rgba(127, 180, 255, 0.05) 1px, transparent 1px);
		background-size: 20px 20px;
		font-size: 12px;
	}
	.tp a {
		color: inherit;
		text-decoration: none;
	}
	.tp-top {
		display: flex;
		align-items: center;
		flex-wrap: wrap;
	}
	.tp-box {
		border: 1.5px solid var(--scr2);
		padding: 8px 12px;
		background: var(--scr);
	}
	.tp-box b {
		display: block;
		font-size: 13px;
		color: #fff;
	}
	.tp-box small {
		color: var(--scrmu);
		display: block;
	}
	.tp-caddy {
		border-color: #4fc1a6;
		cursor: default;
	}
	.tp-caddy small.soon {
		color: var(--or);
	}
	.tp-caddy small.expired {
		color: #ff9b9b;
	}
	.tp-wire-wrap {
		position: relative;
	}
	.tp-rps {
		position: absolute;
		inset-inline-start: 0;
		inset-inline-end: 0;
		bottom: 6px;
		text-align: center;
		font-size: 10.5px;
		color: #4fc1a6;
		white-space: nowrap;
	}
	.tp-node.err {
		border-color: var(--err);
		box-shadow: 0 0 0 1px var(--err);
	}
	.tp-node.warn {
		border-color: var(--or);
	}
	.tp-mm {
		display: grid;
		grid-template-columns: 1fr 1fr;
		gap: 6px;
		padding: 5px 10px 0;
	}
	.mbar {
		display: block;
		height: 5px;
		border: 1px solid var(--scr2);
		position: relative;
	}
	.mbar i {
		position: absolute;
		inset-block: 0;
		inset-inline-start: 0;
		background: #7fb4ff;
	}
	.mbar.hot i {
		background: var(--or);
	}
	.tp-wire {
		height: 2px;
		width: 90px;
		background: repeating-linear-gradient(90deg, #4fc1a6 0 5px, transparent 5px 10px);
		background-size: 20px 2px;
		animation: wire 1.2s linear infinite;
	}
	@keyframes wire {
		to {
			background-position: 20px 0;
		}
	}
	@keyframes wireV {
		to {
			background-position: 0 20px;
		}
	}
	.tp-lbl {
		color: var(--scrmu);
		font-size: 11px;
		margin-inline-start: 10px;
	}
	.tp-rows {
		position: relative;
		margin-inline-start: 72px;
		padding-inline-start: 22px;
	}
	.tp-rows::before {
		content: '';
		position: absolute;
		inset-inline-start: 0;
		top: 0;
		bottom: 30px;
		width: 2px;
		background: repeating-linear-gradient(180deg, #4fc1a6 0 5px, transparent 5px 10px);
		background-size: 2px 20px;
		animation: wireV 1.2s linear infinite;
	}
	.tp-row {
		position: relative;
		display: grid;
		grid-template-columns: repeat(4, 1fr);
		gap: 16px;
		padding-top: 26px;
		align-items: start;
	}
	.tp-row::before {
		content: '';
		position: absolute;
		inset-inline-start: -22px;
		inset-inline-end: 0;
		top: 12px;
		height: 2px;
		background: repeating-linear-gradient(90deg, #4fc1a6 0 5px, transparent 5px 10px);
		background-size: 20px 2px;
		animation: wire 1.2s linear infinite;
	}
	@media (prefers-reduced-motion: reduce) {
		.tp-wire,
		.tp-rows::before,
		.tp-row::before {
			animation: none;
		}
	}
	.tp-node {
		position: relative;
		border: 1.5px solid var(--scr2);
		background: #1a2633;
		min-width: 0;
	}
	.tp-node::before {
		content: '';
		position: absolute;
		inset-inline-start: 18px;
		top: -14px;
		height: 13px;
		width: 2px;
		background: #4fc1a6;
	}
	.tp-nh {
		display: flex;
		justify-content: space-between;
		align-items: baseline;
		gap: 8px;
		padding: 7px 10px;
		border-bottom: 1px solid var(--scr2);
	}
	.tp-nh b {
		color: #fff;
		font-size: 13px;
	}
	.tp-nh .edge {
		color: #4fc1a6;
	}
	.tp-nh span {
		color: var(--scrmu);
		font-size: 11px;
		overflow: hidden;
		text-overflow: ellipsis;
		white-space: nowrap;
	}
	.tp-nh:hover b {
		color: #4fc1a6;
	}
	.tp-svcs {
		padding: 8px;
		display: grid;
		gap: 8px;
	}
	.tp-svc {
		display: block;
		border: 1px solid #3a4c60;
		background: var(--scr);
		padding: 6px 8px;
	}
	.tp-svc:hover {
		border-color: #7fb4ff;
	}
	.tp-svc.warn {
		border-color: var(--hi);
	}
	.tp-svc.err {
		border-color: var(--or);
	}
	.tp-svc.adopted {
		border-style: dashed;
	}
	.tp-sh {
		display: flex;
		align-items: center;
		gap: 7px;
		margin-bottom: 5px;
		min-width: 0;
	}
	.tp-sh b {
		color: #fff;
		font-weight: 500;
	}
	.tp-sh small {
		color: #4fc1a6;
		margin-inline-start: auto;
		font-size: 10.5px;
		white-space: nowrap;
		overflow: hidden;
		text-overflow: ellipsis;
	}
	.tp-sh small.int {
		color: var(--scrmu);
	}
	.led {
		width: 8px;
		height: 8px;
		flex: none;
		display: inline-block;
	}
	.led.g {
		background: var(--ok);
	}
	.led.y {
		background: var(--hi);
	}
	.led.o {
		background: var(--or);
	}
	.tp-ctrs {
		display: flex;
		flex-wrap: wrap;
		gap: 4px;
	}
	.tp-c {
		font-size: 10.5px;
		padding: 1px 6px;
		border: 1px solid;
		white-space: nowrap;
	}
	.tp-c.app {
		border-color: #4fc1a6;
		color: #a6f0d8;
	}
	.tp-c.db {
		border-color: #7fb4ff;
		color: #bcd7ff;
		background: rgba(127, 180, 255, 0.12);
	}
	.tp-c.cache {
		border-color: #6f8296;
		color: #aab8c6;
	}
	.tp-c.worker {
		border-color: #6f8296;
		color: #aab8c6;
		border-style: dashed;
	}
	.tp-c.exp::before {
		content: '◆ ';
		color: #4fc1a6;
	}
	.tp-mini {
		color: var(--scrmu);
		font-size: 10.5px;
		padding: 6px 10px;
	}
	.tp-none {
		padding-top: 26px;
		color: var(--scrmu);
	}
	.tp-empty {
		margin-top: 18px;
		margin-inline-start: 94px;
		display: flex;
		flex-wrap: wrap;
		gap: 6px;
		align-items: center;
		color: var(--scrmu);
	}
	.tp-empty a {
		border: 1px dashed var(--scr2);
		padding: 2px 7px;
		font-size: 11px;
		color: var(--scrmu);
	}
	.tp-empty a:hover {
		color: #fff;
	}
	.tp-leg {
		display: flex;
		gap: 14px;
		flex-wrap: wrap;
		color: var(--scrmu);
		font-size: 11px;
		margin-block: 14px 0;
		margin-inline: 94px 0;
	}
	/* podnožje panela (mockup `.foot`): Topology je unutar Panela, pa se širi do njegovih rubova */
	.tp-foot {
		margin-block: 16px -18px;
		margin-inline: -20px;
		background: var(--panel2);
		padding: 11px 20px;
		display: flex;
		justify-content: space-between;
		align-items: center;
		gap: 14px;
		flex-wrap: wrap;
		font-size: 12.5px;
		color: var(--mu);
		border-block-start: 1px solid var(--soft);
	}
	.tp-foot b {
		color: var(--ink);
		font-weight: 500;
	}
	@media (max-width: 1100px) {
		.tp-row {
			grid-template-columns: repeat(2, 1fr);
		}
	}
	@media (max-width: 640px) {
		.tp-rows {
			margin-inline-start: 12px;
		}
		.tp-row {
			grid-template-columns: 1fr;
		}
		.tp-empty,
		.tp-leg {
			margin-inline-start: 0;
		}
	}
</style>
