<script lang="ts">
	import { canCluster, viewingAs } from '../access';
	import { refreshStatus, session } from '../session.svelte.ts';
	import { goto } from '$app/navigation';
	import { api, describe, type CodedWarning, type NodeMode, type NodeSummary, type OsUpdatesView } from '../api';
	import { codeText } from '../errorInfo';
	import { when } from '../format';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Code from '../ui/Code.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import { nodeMode } from './nodes';
	import RollingUpdate from './RollingUpdate.svelte';

	/**
	 * Sustav i ažuriranja noda: zadnja provjera (paketi), provjera, ažuriranje i restart kao poslovi. Uz to način rada
	 * (samo SSH ili agent): prebacivanje uz potvrdu, pa posao; upozorenja poslužitelja ostaju na zaslonu uz poveznicu
	 * na posao. Edge je uvijek na SSH-u (na njemu je kontroler).
	 */
	interface Props {
		node: NodeSummary;
		/** svi nodeovi (modal ažuriranja prikazuje redoslijed) */
		nodes: NodeSummary[];
		/** ponovno učitavanje noda (nakon prebacivanja načina koje ostaje na zaslonu zbog upozorenja) */
		onchanged?: () => void | Promise<void>;
	}

	let { node, nodes, onchanged }: Props = $props();

	const SHOWN = 40;

	let view = $state<OsUpdatesView | null>(null);
	let error = $state<string | null>(null);
	let modal = $state<'single' | 'reboot' | null>(null);
	let busy = $state(false);

	const s = $derived(view?.status ?? null);
	const rhel = $derived(node.os?.family === 'rhel');

	$effect(() => {
		const name = node.name;
		api.osUpdates(name).then(
			(v) => (view = v),
			(e) => (error = describe(e))
		);
	});

	async function check() {
		busy = true;
		error = null;
		try {
			const r = await api.osUpdatesCheck(node.name);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	/** ažuriranje, provjera i restart traže node.manage; u „prikaži kao“ samo pregled */
	const manage = $derived(canCluster(session.me, 'node.manage'));
	const ro = $derived(viewingAs(session.me));

	const mode = $derived(nodeMode(node));
	const otherMode = $derived<NodeMode>(mode === 'agent' ? 'ssh' : 'agent');
	/** agent šalje preko wg0: node i edge trebaju wg IP (kontroler to ionako provjerava, NO_WG_IP) */
	const wgReady = $derived.by(() => {
		const edge = nodes.find((n) => n.edge);
		return !!node.wgIp && (!edge || !!edge.wgIp);
	});
	let confirmMode = $state<NodeMode | null>(null);
	let modeBusy = $state(false);
	let modeError = $state<string | null>(null);
	let modeResult = $state<{ jobId: string; warnings: CodedWarning[] } | null>(null);

	async function switchMode() {
		const to = confirmMode;
		confirmMode = null;
		if (!to) return;
		modeBusy = true;
		modeError = null;
		modeResult = null;
		try {
			if (!session.status) await refreshStatus();
			const r = await api.setNodeMode(node.name, to, session.status?.head ?? null);
			if (r.warnings?.length) {
				modeResult = { jobId: r.jobId, warnings: r.warnings };
				// korisnik ostaje ovdje: čip i gumb moraju pokazati novi način
				await onchanged?.();
			} else await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			modeError = describe(e);
		} finally {
			modeBusy = false;
		}
	}
</script>

<div class="gm">
	<div>
		<dl class="dl2">
			<dt>{t('sustav.sustav')}</dt>
			<dd>
				{#if node.os?.id}{t('sustav.obitelj', { os: `${node.os.id} ${node.os.version ?? ''}`.trim(), obitelj: node.os.family ?? '?' })}
					<span class="mu">({rhel ? 'dnf' : 'apt'})</span>{:else}<span class="mu">{t('node.nema')}</span>{/if}
			</dd>
			<dt>{t('sustav.kernel')}</dt>
			<dd>
				{s?.kernel ?? t('node.nema')}
				{#if s?.rebootRequired}<Chip variant="drift">{t('sustav.noviKernel')}</Chip>{/if}
			</dd>
			<dt>{t('sustav.zadnjiRestart')}</dt>
			<dd>{s?.lastBoot ? when(s.lastBoot) : t('node.nema')}</dd>
			<dt>{t('sustav.repozitoriji')}</dt>
			<dd class="mu">{s?.repos.length ? s.repos.join(', ') : t('node.nema')}</dd>
			<dt>{t('sustav.prozor')}</dt>
			<dd>{node.updateWindow ?? t('sustav.bezProzora')} {#if node.updateWindow}<span class="mu">UTC</span>{/if}</dd>
			<dt>{t('sustav.provjereno')}</dt>
			<dd>{s?.checkedAt ? when(s.checkedAt) : t('node.nema')}</dd>
		</dl>

		<section class="mode" data-testid="node-mode">
			<h3 class="s">
				{t('nacinRada.naslov')}
				<Chip variant={mode === 'agent' ? 'primary' : 'ghost'}>{t(`nacinRada.${mode}`)}</Chip>
				{#if mode === 'agent'}
					<span class="mu"
						>{node.agentLastPush ? t('nacinRada.zadnjiPush', { kada: when(node.agentLastPush) }) : t('nacinRada.bezPusha')}</span
					>
				{/if}
			</h3>
			<p class="mu small-p">{mode === 'agent' ? t('nacinRada.opisAgent') : t('nacinRada.opisSsh')}</p>
			{#if node.edge}
				<p class="mu small-p">{t('nacinRada.edge')}</p>
			{:else if manage}
				{#if otherMode === 'agent' && !wgReady}<div class="note gap">{t('nacinRada.bezWg')}</div>{/if}
				<Btn
					disabled={modeBusy || ro || (otherMode === 'agent' && !wgReady)}
					onclick={() => (confirmMode = otherMode)}>{otherMode === 'agent' ? t('nacinRada.ukljuci') : t('nacinRada.iskljuci')}</Btn
				>
			{/if}
			{#if modeError}<div class="note bad gap top" role="alert">{modeError}</div>{/if}
			{#if modeResult}
				<div class="note gap top" role="status">
					{t('nacinRada.upozorenja')}
					<ul>{#each modeResult.warnings as w, i (i)}<li>{codeText(w.code) ?? w.message}</li>{/each}</ul>
					<a class="u" href="/jobs/{modeResult.jobId}">{t('posao.otvori')}</a>
				</div>
			{/if}
		</section>

		{#if error}<div class="note bad gap" role="alert">{error}</div>{/if}
		{#if view?.error}
			<div class="note bad gap">{t('sustav.greska', { kada: when(view.errorAt), poruka: view.error })}</div>
		{/if}
		{#if s?.dockerHeld}<div class="note gap">{t('sustav.dockerHeld')}</div>{/if}
		{#if view?.plannedReboot}
			<div class="note info gap">
				{t('sustav.restartPlan', {
					od: when(view.plannedReboot.windowStart),
					do: when(view.plannedReboot.windowEnd),
					stanje: view.plannedReboot.message ?? view.plannedReboot.state
				})}
			</div>
		{/if}

		<h3 class="s">
			{t('sustav.dostupna')}
			{#if s}<span class="mu">{t('sustav.dostupnaPod', { n: s.available, s: s.security })}</span>{/if}
		</h3>
		{#if !view}
			<p class="mu">{t('node.ucitavam')}</p>
		{:else if !s}
			<p class="empty">{t('sustav.nijeProvjereno')}</p>
		{:else if s.packages.length === 0}
			<p class="empty">{t('sustav.azuran')}</p>
		{:else}
			<table class="tight pk">
				<thead>
					<tr><th>{t('sustav.paket')}</th><th>{t('sustav.sada')}</th><th>{t('sustav.novo')}</th><th></th></tr>
				</thead>
				<tbody>
					{#each s.packages.slice(0, SHOWN) as p (p.name)}
						<tr>
							<td>{p.name}</td>
							<td class="mu">{p.current ?? '?'}</td>
							<td>{p.available}</td>
							<td>
								{#if p.security}<Chip variant="primary">{t('sustav.sigurnosno')}</Chip>{/if}
								{#if p.name.startsWith('docker-ce')}<span class="mu small">{t('sustav.liveRestore')}</span>{/if}
							</td>
						</tr>
					{/each}
					{#if s.packages.length > SHOWN}
						<tr><td colspan="4" class="mu">{t('sustav.jos', { n: s.packages.length - SHOWN })}</td></tr>
					{/if}
				</tbody>
			</table>
		{/if}

		{#if manage}
			<div class="btns acts">
				<Btn variant="primary" disabled={busy || ro || (s?.available ?? 0) === 0} onclick={() => (modal = 'single')}
					>{t('sustav.azuriraj')}</Btn
				>
				<Btn disabled={busy || ro} onclick={check}>{t('sustav.provjeri')}</Btn>
				<Btn variant={s?.rebootRequired ? 'dark' : 'default'} disabled={busy || ro} onclick={() => (modal = 'reboot')}
					>{t('sustav.samoRestart')}</Btn
				>
			</div>
		{/if}
	</div>
	<Code
		title={t('sustav.stoRadi')}
		meta={rhel ? 'dnf' : 'apt'}
		text={t('sustav.skripta', {
			upgrade: rhel ? 'dnf -y upgrade --refresh' : 'apt-get update && apt-get -y full-upgrade',
			provjera: rhel ? 'needs-restarting -r' : 'test -f /var/run/reboot-required'
		})}
	/>
</div>

<Confirm
	open={confirmMode !== null}
	message={t(confirmMode === 'agent' ? 'nacinRada.potvrdaAgent' : 'nacinRada.potvrdaSsh', { node: node.name })}
	confirmLabel={t('nacinRada.potvrdi')}
	onconfirm={switchMode}
	oncancel={() => (confirmMode = null)}
/>

{#if modal}
	<RollingUpdate {nodes} selected={[node.name]} mode={modal} onclose={() => (modal = null)} />
{/if}

<style>
	.dl2 {
		display: grid;
		grid-template-columns: 150px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
		margin-bottom: 20px;
	}

	.dl2 dt {
		color: var(--mu);
	}

	.dl2 dd :global(.chip) {
		margin-inline-start: 6px;
	}

	.gap {
		margin-bottom: 14px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 8px;
	}

	h3.s .mu {
		font-weight: 400;
	}

	.pk {
		margin-bottom: 4px;
	}

	.small {
		font-size: 11.5px;
		margin-inline-start: 6px;
	}

	.empty {
		padding: 18px 0;
	}

	.acts {
		margin-top: 16px;
	}

	.mode {
		margin-bottom: 22px;
		padding-bottom: 18px;
		border-bottom: 1px dashed var(--soft);
	}

	.small-p {
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	.top {
		margin-top: 12px;
	}

	.mode ul {
		margin-block: 6px 8px;
		padding-inline-start: 18px;
	}
</style>
