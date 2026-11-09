<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe, type NodeSummary, type RebootPolicy } from '../api';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import { portal } from '../ui/portal';
	import { rollingOrder } from './nodes';

	/**
	 * Modal ažuriranja OS-a: postupno na više nodeova (`rolling`), jedan node (`single`) ili samo restart (`reboot`).
	 * Redoslijed je onaj kontrolera: nodeovi bez servisa, pa sa servisima, edge zadnji i sam. Pokretanje traži potvrdu
	 * i vodi na stranicu posla.
	 */
	interface Props {
		nodes: NodeSummary[];
		selected: string[];
		mode: 'rolling' | 'single' | 'reboot';
		onclose: () => void;
	}

	let { nodes, selected, mode, onclose }: Props = $props();

	/** node u pripremi (ili s neuspjelom pripremom) nije spreman za ažuriranje */
	const ready = (n: NodeSummary) => !n.provisioning;

	// svjesno samo početni odabir: korisnik ga dalje mijenja sam
	// svelte-ignore state_referenced_locally
	let chosen = $state<string[]>(selected.filter((s) => nodes.find((n) => n.name === s && ready(n))));
	let parallel = $state<1 | 2 | 4>(1);
	let reboot = $state<RebootPolicy | 'default'>('default');
	let backup = $state(true);
	let dockerRestart = $state(false);
	let filter = $state('');
	let confirmOpen = $state(false);
	let busy = $state(false);
	let error = $state<string | null>(null);

	const order = $derived(rollingOrder(nodes, chosen));
	const visible = $derived(
		nodes.filter((n) => !filter.trim() || n.name.toLowerCase().includes(filter.trim().toLowerCase()))
	);
	const noWindow = $derived(
		reboot === 'window' ? nodes.filter((n) => chosen.includes(n.name) && !n.updateWindow).map((n) => n.name) : []
	);
	const title = $derived(mode === 'reboot' ? t('azuriranje.naslovRestart') : t('azuriranje.naslov'));
	const confirmMessage = $derived(
		mode === 'reboot'
			? t('azuriranje.potvrdaRestart', { node: chosen[0] ?? '' })
			: mode === 'single'
				? t('azuriranje.potvrdaJedan', { node: chosen[0] ?? '' })
				: t('azuriranje.potvrda', { n: chosen.length, lista: order.flatMap((g) => g.nodes).join(', ') })
	);

	function toggle(name: string, on: boolean) {
		chosen = on ? [...new Set([...chosen, name])] : chosen.filter((n) => n !== name);
	}

	function pick(which: 'updates' | 'all' | 'none') {
		chosen =
			which === 'none'
				? []
				: nodes.filter((n) => ready(n) && (which === 'all' || (n.updates?.available ?? 0) > 0)).map((n) => n.name);
	}

	async function run() {
		confirmOpen = false;
		busy = true;
		error = null;
		const opts = {
			backup,
			reboot: reboot === 'default' ? null : reboot,
			dockerRestart: dockerRestart ? true : null
		};
		try {
			const r =
				mode === 'reboot'
					? await api.rebootNode(chosen[0])
					: mode === 'single'
						? await api.updateNode(chosen[0], opts)
						: await api.rollingUpdate({ nodes: chosen, parallel, ...opts });
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && !confirmOpen) onclose();
	}

	const policies: { id: RebootPolicy | 'default'; label: string }[] = [
		{ id: 'default', label: 'azuriranje.zadano' },
		{ id: 'if-needed', label: 'azuriranje.ifNeeded' },
		{ id: 'never', label: 'azuriranje.never' },
		{ id: 'window', label: 'azuriranje.window' }
	];
</script>

<svelte:window {onkeydown} />

<div class="scrim" use:portal>
	<div class="sh dlg">
		<div class="box" role="dialog" aria-modal="true" aria-labelledby="ru-title">
			<h2 id="ru-title">{title}</h2>

			<div class="field">
				<span class="flabel">{t('azuriranje.nodeovi')}</span>
				{#if mode === 'rolling'}
					<div>
						<div class="pick">
							<input type="text" placeholder={t('azuriranje.filter')} aria-label={t('azuriranje.filter')} bind:value={filter} />
							<button type="button" class="link" onclick={() => pick('updates')}>{t('azuriranje.samoSAzuriranjima')}</button>
							<button type="button" class="link" onclick={() => pick('all')}>{t('azuriranje.svi')}</button>
							<button type="button" class="link" onclick={() => pick('none')}>{t('azuriranje.nijedan')}</button>
						</div>
						<div class="list">
							{#each visible as n (n.name)}
								<label class="row" class:off={!ready(n)}>
									<input
										type="checkbox"
										checked={chosen.includes(n.name)}
										disabled={!ready(n)}
										onchange={(e) => toggle(n.name, e.currentTarget.checked)}
									/>
									<span>{n.name}{#if n.edge} <Chip variant="ghost">edge</Chip>{/if}</span>
									<span class="mu">
										{#if !ready(n)}{t(`nodeovi.priprema.${n.provisioning}`)}{:else if n.updates}{n.updates.available}{#if n.updates.security}{' '}<span class="sec">{t('nodeovi.sig', { n: n.updates.security })}</span>{/if}{:else}{t('nodeovi.nijeProvjereno')}{/if}
									</span>
								</label>
							{/each}
						</div>
						<small class="mu">{t('azuriranje.odabrano', { n: chosen.length, ukupno: nodes.length })}</small>
					</div>
				{:else}
					<div class="chips">{#each chosen as n (n)}<Chip>{n}</Chip>{/each}</div>
				{/if}
			</div>

			{#if mode === 'rolling'}
				<div class="field">
					<span class="flabel">{t('azuriranje.istovremeno')}</span>
					<div class="radio" role="radiogroup" aria-label={t('azuriranje.istovremeno')}>
						{#each [1, 2, 4] as k (k)}
							<label><input type="radio" name="ru-par" value={k} bind:group={parallel} />{k}</label>
						{/each}
					</div>
				</div>
			{/if}

			{#if mode !== 'reboot'}
				<div class="field">
					<span class="flabel">{t('azuriranje.restart')}</span>
					<div>
						<div class="radio" role="radiogroup" aria-label={t('azuriranje.restart')}>
							{#each policies as p (p.id)}
								<label><input type="radio" name="ru-reboot" value={p.id} bind:group={reboot} />{t(p.label)}</label>
							{/each}
						</div>
						{#if reboot === 'default'}<small class="mu">{t('azuriranje.zadanoOpis')}</small>{/if}
						{#if noWindow.length > 0}
							<p class="err">{t('azuriranje.bezProzora', { nodeovi: noWindow.join(', ') })}</p>
						{/if}
					</div>
				</div>
				<div class="field">
					<span class="flabel">{t('azuriranje.prije')}</span>
					<label class="check"><input type="checkbox" bind:checked={backup} /> {t('azuriranje.backup')}</label>
				</div>
				<div class="field">
					<span class="flabel">{t('azuriranje.docker')}</span>
					<label class="check"><input type="checkbox" bind:checked={dockerRestart} /> {t('azuriranje.dockerRestart')}</label>
				</div>
			{/if}

			<h3>{t('azuriranje.redoslijed')}</h3>
			<ol class="order" aria-label={t('azuriranje.redoslijed')}>
				{#each mode === 'rolling' ? order : [] as g, i (g.group)}
					<li>
						<span class="n">{i + 1}.</span>
						<span><b>{t(`azuriranje.grupa.${g.group}`)}</b>: {g.nodes.join(', ')}</span>
					</li>
				{/each}
				<li class="meta">
					<span class="n">·</span><span>{mode === 'reboot' ? t('azuriranje.poNoduRestart') : t('azuriranje.poNodu')}</span>
				</li>
				<li class="meta"><span class="n">!</span><span>{t('azuriranje.stani')}</span></li>
			</ol>
			<p class="mu pad">{t('azuriranje.pad')}</p>

			{#if error}<div class="note bad" role="alert">{error}</div>{/if}
			{#if chosen.length === 0}<p class="err">{t('azuriranje.bezOdabira')}</p>{/if}
			<div class="btns">
				<Btn variant="primary" disabled={busy || chosen.length === 0 || noWindow.length > 0} onclick={() => (confirmOpen = true)}
					>{t('azuriranje.pokreni')}</Btn
				>
				<Btn onclick={onclose}>{t('azuriranje.zatvori')}</Btn>
			</div>
		</div>
	</div>
</div>

<Confirm
	open={confirmOpen}
	message={confirmMessage}
	confirmLabel={mode === 'reboot' ? t('azuriranje.potvrdaRestartDa') : t('azuriranje.potvrdaDa')}
	onconfirm={run}
	oncancel={() => (confirmOpen = false)}
/>

<style>
	.scrim {
		position: fixed;
		inset: 0;
		z-index: 40;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: start center;
		padding: 7vh 20px 20px;
		overflow: auto;
	}

	.dlg {
		width: 680px;
		max-width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px 20px;
		display: grid;
		gap: 4px;
	}

	h2 {
		font: 600 26px/1.1 var(--cond);
		margin-bottom: 14px;
	}

	h3 {
		font-size: 13.5px;
		margin: 8px 0 4px;
	}

	.field {
		grid-template-columns: 130px 1fr;
		align-items: start;
	}

	.field .flabel {
		padding-top: 4px;
	}

	.flabel {
		font-weight: 700;
	}

	.pick {
		display: flex;
		gap: 12px;
		align-items: center;
		margin-bottom: 6px;
		font-size: 12px;
	}

	.pick input {
		flex: 1;
	}

	.link {
		background: none;
		border: 0;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		cursor: pointer;
		white-space: nowrap;
	}

	.list {
		border: 2px solid var(--ink);
		max-height: 190px;
		overflow: auto;
		background: #fff;
	}

	.row {
		display: grid;
		grid-template-columns: 22px 1fr auto;
		gap: 6px;
		align-items: center;
		padding: 5px 10px;
		font-size: 12.5px;
		border-bottom: 1px dashed var(--soft);
		cursor: pointer;
	}

	.row.off {
		cursor: default;
		color: var(--mu);
	}

	.row:last-child {
		border-bottom: 0;
	}

	.row input {
		accent-color: var(--ink);
	}

	.sec {
		color: var(--or2);
	}

	.chips {
		display: flex;
		gap: 6px;
		flex-wrap: wrap;
	}

	.order {
		list-style: none;
		font-size: 13px;
	}

	.order li {
		display: grid;
		grid-template-columns: 26px 1fr;
		padding: 6px 0;
		border-bottom: 1px dashed var(--soft);
	}

	.order li:last-child {
		border-bottom: 0;
	}

	.order b {
		font-weight: 500;
	}

	.order .n {
		color: var(--or2);
		font-weight: 700;
	}

	.order .meta {
		color: var(--mu);
		font-size: 12.5px;
	}

	.pad {
		font-size: 12px;
		margin-top: 8px;
	}

	.btns {
		margin-top: 14px;
	}
</style>
