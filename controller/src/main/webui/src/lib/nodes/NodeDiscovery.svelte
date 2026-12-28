<script lang="ts">
	import { goto } from '$app/navigation';
	import {
		api,
		describe,
		type AdoptImportResult,
		type CaddyPlan,
		type ComposeProject,
		type DiscoveryReport,
		type ExternalCaddyView,
		type Proxy
	} from '../api';
	import { canCluster } from '../access';
	import { deriveServiceName, groupRisks } from '../adopt';
	import { short } from '../format';
	import { t } from '../i18n/t';
	import ExternalCaddy from '../caddy/ExternalCaddy.svelte';
	import SaveFeedback from '../SaveFeedback.svelte';
	import { refreshStatus, session } from '../session.svelte';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import Led from '../ui/Led.svelte';
	import Panel from '../ui/Panel.svelte';

	/** Otkrivanje preuzetog servera (plan 2): rizici, compose projekti za preuzimanje, proxy i samostalni kontejneri. */
	interface Props {
		node: string;
	}

	let { node }: Props = $props();
	const name = $derived(node);

	let report = $state<DiscoveryReport | null>(null);
	let loading = $state(false);
	let loadError = $state<string | null>(null);
	/** projekt → ime servisa pod kojim je preuzet u ovoj sesiji stranice */
	let imported = $state<Record<string, string>>({});

	// dijalog uvoza projekta
	let importing = $state<ComposeProject | null>(null);
	let serviceName = $state('');
	let importBusy = $state(false);
	let importError = $state<unknown>(null);
	let importResult = $state<AdoptImportResult | null>(null);

	// dijalog preuzimanja Caddyja
	let caddyOpen = $state(false);
	let caddyPlan = $state<CaddyPlan | null>(null);
	let caddyError = $state<unknown>(null);
	let caddyBusy = $state(false);
	let caddyConfirm = $state(false);
	/** dijalog „Zadrži moj Caddy“: ime kontejnera (prazno: korisnik ga upisuje), null kad je zatvoren */
	let keepCaddy = $state<string | null>(null);
	const gateway = $derived((session.status?.gatewayNode ?? session.status?.edgeNode) === name);
	/** način vlastitog Caddyja; null bez prava na postavke klastera ili dok nije učitan */
	let external = $state<ExternalCaddyView | null>(null);
	const kept = $derived(external?.enabled === true);
	const canKeep = $derived(external !== null && !kept);

	const groups = $derived(report ? groupRisks(report.risks) : []);
	const riskLed = { danger: 'err', warn: 'warn', info: 'off' } as const;

	$effect(() => {
		load(name);
	});

	$effect(() => {
		if (!gateway || !canCluster(session.me, 'cluster.settings')) return;
		// dodatak otkrivanju: greška samo skriva ponudu
		api.externalCaddy().then(
			(x) => (external = x),
			() => (external = null)
		);
	});

	async function load(n: string) {
		loading = true;
		loadError = null;
		try {
			report = await api.discovery(n);
		} catch (e) {
			report = null;
			loadError = describe(e);
		} finally {
			loading = false;
		}
	}

	function openImport(p: ComposeProject) {
		importing = p;
		serviceName = deriveServiceName(p.name);
		importError = null;
		importResult = null;
	}

	async function runImport() {
		if (!importing) return;
		importBusy = true;
		importError = null;
		try {
			const svc = serviceName.trim();
			importResult = await api.adoptImport(name, importing.name, svc);
			imported[importing.name] = svc || deriveServiceName(importing.name);
			await refreshStatus();
		} catch (e) {
			importError = e;
		} finally {
			importBusy = false;
		}
	}

	async function openCaddy() {
		caddyOpen = true;
		caddyPlan = null;
		caddyError = null;
		caddyBusy = true;
		try {
			caddyPlan = await api.caddyPlan(name);
		} catch (e) {
			caddyError = e;
		} finally {
			caddyBusy = false;
		}
	}

	async function takeover() {
		caddyConfirm = false;
		caddyBusy = true;
		caddyError = null;
		try {
			const r = await api.caddyTakeover(name);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			caddyError = e;
		} finally {
			caddyBusy = false;
		}
	}

	function isCaddy(p: Proxy): boolean {
		const img = p.image.toLowerCase().split('@')[0];
		const last = img.slice(img.lastIndexOf('/') + 1);
		return last.startsWith('caddy');
	}

	function gib(bytes: number): string {
		return bytes < 0 ? t('otkrivanje.nepoznato') : `${(bytes / 1024 ** 3).toFixed(1)} G`;
	}
</script>

<div class="bar">
	{#if report}
		<span class="mu">{t('otkrivanje.meta', { os: report.os || '?', docker: report.dockerVersion || '?' })}</span>
	{/if}
	<span class="sp"></span>
	<Btn disabled={loading} onclick={() => load(name)}>{t('otkrivanje.osvjezi')}</Btn>
</div>

{#if loading && !report}
	<div class="note info" role="status">{t('otkrivanje.ucitavam')}</div>
{:else if loadError}
	<div class="note bad" role="alert">{loadError}</div>
{/if}

{#if report}
	<div class="stack">
		{#if report.warnings.length > 0}
			<div class="note">
				<b>{t('otkrivanje.upozorenja')}</b>
				<ul>
					{#each report.warnings as w, i (i)}<li>{w}</li>{/each}
				</ul>
			</div>
		{/if}

		<div class="g2">
			<Panel legend={t('otkrivanje.rizici')} sub={String(report.risks.length)}>
				{#if groups.length === 0}
					<p class="mu">{t('otkrivanje.bezRizika')}</p>
				{:else}
					{#each groups as g (g.level)}
						<div class="rg {g.level}">
							<h3>{t(`otkrivanje.razina.${g.level}`)} <span class="mu">({g.risks.length})</span></h3>
							{#each g.risks as r, i (i)}
								<div class="att"><Led state={riskLed[g.level]} /><span>{r.message}</span><span></span></div>
							{/each}
						</div>
					{/each}
				{/if}
			</Panel>
			<Panel legend={t('otkrivanje.sustav')}>
				<dl class="dl2">
					<dt>{t('otkrivanje.os')}</dt>
					<dd>{report.os || t('otkrivanje.nepoznato')}</dd>
					<dt>docker</dt>
					<dd>{report.dockerVersion || t('otkrivanje.nepoznato')}</dd>
					<dt>{t('otkrivanje.vatrozid')}</dt>
					<dd>{report.firewall}</dd>
					<dt>{t('otkrivanje.disk')}</dt>
					<dd>{gib(report.diskFreeBytes)}</dd>
					<dt>sshd</dt>
					<dd>
						{#each Object.entries(report.sshd) as [k, v] (k)}<span class="kv">{k} <b>{v}</b></span>{:else}{t(
								'otkrivanje.nepoznato'
							)}{/each}
					</dd>
					<dt>{t('otkrivanje.kljucevi')}</dt>
					<dd>{report.authorizedKeys}</dd>
					<dt>{t('otkrivanje.volumeni')}</dt>
					<dd>{report.volumes.length ? report.volumes.join(', ') : t('otkrivanje.nista')}</dd>
				</dl>
			</Panel>
		</div>

		<Panel legend={t('otkrivanje.projekti')} sub={String(report.projects.length)}>
			{#if report.projects.length === 0}
				<p class="mu">{t('otkrivanje.bezProjekata')}</p>
			{:else}
				<table>
					<thead>
						<tr>
							<th>{t('otkrivanje.projekt')}</th>
							<th>{t('otkrivanje.direktorij')}</th>
							<th>{t('otkrivanje.kontejneri')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each report.projects as p (p.name)}
							<tr>
								<td><b>{p.name}</b></td>
								<td class="mu">
									{p.workingDir ?? '?'}
									{#each p.configFiles as f (f)}<div class="file">{f}</div>{/each}
								</td>
								<td>
									{#each p.containers as c (c.id)}
										<div class="ctr">
											<Led state={c.state === 'running' ? 'ok' : 'off'} title={c.state} />
											{c.service ?? c.name}
											<span class="mu">{c.image}</span>
											{#each c.ports as port (port)}<Chip variant="ghost">{port}</Chip>{/each}
										</div>
									{/each}
								</td>
								<td class="r">
									{#if imported[p.name]}
										<a class="u" href="/services/{imported[p.name]}"
											>{t('otkrivanje.preuzetKao', { ime: imported[p.name] })}</a
										>
									{:else}
										<Btn variant="dark" onclick={() => openImport(p)}>{t('otkrivanje.preuzmi')}</Btn>
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
		</Panel>

		<Panel legend={t('otkrivanje.proxy')} sub={String(report.proxies.length)}>
			{#if report.proxies.length === 0}
				<p class="mu">{t('otkrivanje.bezProxyja')}</p>
			{:else}
				<table>
					<thead>
						<tr>
							<th>{t('otkrivanje.kontejner')}</th>
							<th>{t('otkrivanje.slika')}</th>
							<th>{t('otkrivanje.konfiguracija')}</th>
							<th>{t('otkrivanje.mreze')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each report.proxies as p (p.container)}
							<tr>
								<td><b>{p.container}</b>{#if p.project}<div class="mu file">{p.project}</div>{/if}</td>
								<td>{p.image}</td>
								<td class="mu">{p.configHostPath ?? '—'}</td>
								<td class="mu">{p.networks.join(', ')}</td>
								<td class="r">
									{#if isCaddy(p) && !kept}
										<Btn variant="primary" onclick={openCaddy}>{t('otkrivanje.preuzmiCaddy')}</Btn>
										{#if canKeep}<Btn onclick={() => (keepCaddy = p.container)}>{t('caddy.vlastitiZadrzi')}</Btn>{/if}
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
			{#if kept}
				<!-- kontejner određuje cluster.yml: vlastiti image se u tablici ne mora prepoznati -->
				<p>{t('caddy.vlastitiNaslov')}: <code>{external?.container}</code></p>
				<div class="btns"><Btn variant="primary" onclick={openCaddy}>{t('otkrivanje.preuzmiCaddy')}</Btn></div>
			{:else if canKeep}
				<button type="button" class="link" onclick={() => (keepCaddy = '')}>{t('caddy.vlastitiDrugi')}</button>
			{/if}
		</Panel>

		<Panel legend={t('otkrivanje.samostalni')} sub={String(report.standalone.length)}>
			<p class="mu desc">{t('otkrivanje.samostalniOpis')}</p>
			{#if report.standalone.length === 0}
				<p class="mu">{t('otkrivanje.bezSamostalnih')}</p>
			{:else}
				<table class="tight">
					<thead>
						<tr>
							<th>{t('otkrivanje.kontejner')}</th>
							<th>{t('otkrivanje.slika')}</th>
							<th>{t('otkrivanje.stanje')}</th>
							<th>{t('otkrivanje.portovi')}</th>
						</tr>
					</thead>
					<tbody>
						{#each report.standalone as c (c.id)}
							<tr>
								<td><b>{c.name}</b></td>
								<td>{c.image}</td>
								<td><Led state={c.state === 'running' ? 'ok' : 'off'} /> {c.state}</td>
								<td class="mu">{c.ports.join(', ') || '—'}</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{/if}
		</Panel>
	</div>
{/if}

{#if importing}
	<div class="scrim">
		<div class="sh dlg">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="imp-title">
				<h2 id="imp-title">{t('otkrivanje.uvozNaslov', { projekt: importing.name })}</h2>
				<p class="mu desc">{t('otkrivanje.uvozOpis')}</p>
				{#if importResult}
					<div class="note info" role="status">{t('otkrivanje.uvezeno', { commit: short(importResult.commit) })}</div>
					{#if importResult.notes.length > 0}
						<div class="note">
							<b>{t('otkrivanje.uvozBiljeske')}</b>
							<ul>
								{#each importResult.notes as n, i (i)}<li>{n}</li>{/each}
							</ul>
						</div>
					{/if}
					<div class="btns">
						<Btn variant="dark" href="/services/{imported[importing.name]}">{t('otkrivanje.otvoriServis')}</Btn>
						<Btn onclick={() => (importing = null)}>{t('otkrivanje.zatvori')}</Btn>
					</div>
				{:else}
					<div class="field">
						<label for="svc">{t('otkrivanje.imeServisa')}<small>{t('noviNode.imeOpis')}</small></label>
						<input id="svc" type="text" autocomplete="off" bind:value={serviceName} />
					</div>
					<SaveFeedback result={null} error={importError} />
					<div class="btns">
						<Btn variant="primary" disabled={importBusy || !serviceName.trim()} onclick={runImport}
							>{importBusy ? t('otkrivanje.uvozim') : t('otkrivanje.uvezi')}</Btn
						>
						<Btn onclick={() => (importing = null)}>{t('potvrda.odustani')}</Btn>
					</div>
				{/if}
			</div>
		</div>
	</div>
{/if}

{#if caddyOpen}
	<div class="scrim">
		<div class="sh dlg">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="cad-title">
				<h2 id="cad-title">{t('otkrivanje.caddyNaslov')}</h2>
				{#if caddyBusy && !caddyPlan}
					<p class="mu">{t('otkrivanje.caddyUcitavam')}</p>
				{/if}
				{#if caddyPlan}
					<p class="mu desc">{t('otkrivanje.caddyOpis')}</p>
					<h3>{t('otkrivanje.caddyDomene')}</h3>
					<div class="chips">
						{#each caddyPlan.domains as d (d)}<Chip>{d}</Chip>{:else}<span class="mu">{t('otkrivanje.nista')}</span>{/each}
					</div>
					<h3>{t('otkrivanje.caddyMreze')}</h3>
					<div class="chips">
						{#each caddyPlan.networks as n (n)}<Chip variant="ghost">{n}</Chip>{:else}<span class="mu"
								>{t('otkrivanje.nista')}</span
							>{/each}
					</div>
					{#if caddyPlan.warnings.length > 0}
						<div class="note">
							<b>{t('otkrivanje.caddyUpozorenja')}</b>
							<ul>
								{#each caddyPlan.warnings as w, i (i)}<li>{w}</li>{/each}
							</ul>
						</div>
					{/if}
				{/if}
				<SaveFeedback result={null} error={caddyError} />
				<div class="btns">
					{#if caddyPlan}
						<Btn variant="primary" disabled={caddyBusy} onclick={() => (caddyConfirm = true)}
							>{t('otkrivanje.caddyPokreni')}</Btn
						>
					{/if}
					<Btn onclick={() => (caddyOpen = false)}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

{#if keepCaddy !== null}
	<div class="scrim">
		<div class="sh dlg">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="keep-title">
				<h2 id="keep-title">{t('caddy.vlastitiZadrzi')}</h2>
				<ExternalCaddy container={keepCaddy} mode="setup" onclose={() => (keepCaddy = null)} />
			</div>
		</div>
	</div>
{/if}

<Confirm
	open={caddyConfirm}
	message={t('otkrivanje.caddyPotvrda', { node: name })}
	confirmLabel={t('otkrivanje.caddyPotvrdaDa')}
	onconfirm={takeover}
	oncancel={() => (caddyConfirm = false)}
/>

<style>
	.bar {
		display: flex;
		align-items: center;
		gap: 14px;
		margin-bottom: 18px;
		font-size: 12.5px;
	}

	.bar .sp {
		flex: 1;
	}

	.rg + .rg {
		margin-top: 14px;
	}

	.rg h3 {
		font-size: 13px;
		text-transform: uppercase;
		letter-spacing: 0.04em;
		margin-bottom: 2px;
	}

	.rg.danger h3 {
		color: var(--err);
	}

	.rg.warn h3 {
		color: var(--or2);
	}

	.dl2 {
		display: grid;
		grid-template-columns: 150px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
	}

	.dl2 dt {
		color: var(--mu);
	}

	.kv {
		display: inline-block;
		margin-inline-end: 12px;
		white-space: nowrap;
	}

	.kv b {
		font-weight: 500;
	}

	.file {
		font-size: 11.5px;
	}

	.ctr {
		font-size: 12.5px;
		display: flex;
		gap: 6px;
		align-items: center;
		flex-wrap: wrap;
	}

	.r {
		text-align: end;
	}

	td {
		vertical-align: top;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 12px;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 40;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: start center;
		padding: 9vh 20px 20px;
		overflow: auto;
	}

	.dlg {
		width: 640px;
		max-width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px 20px;
		display: grid;
		gap: 10px;
	}

	.box h2 {
		font: 600 24px/1.1 var(--cond);
	}

	.box h3 {
		font-size: 13px;
		margin-top: 6px;
	}

	.chips {
		display: flex;
		gap: 6px;
		flex-wrap: wrap;
	}

	.box .btns {
		margin-top: 8px;
	}
</style>
