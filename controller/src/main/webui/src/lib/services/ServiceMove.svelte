<script lang="ts">
	import { goto } from '$app/navigation';
	import { canCluster, viewingAs } from '../access';
	import { api, describe, type MoveOptions } from '../api';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Deny from '../ui/Deny.svelte';
	import { portal } from '../ui/portal';
	import { MOVE_ATTENTION_KINDS, MOVE_UNKNOWN_KIND } from '../upgrade';
	import { blocking, candidateLabel, dataGb, downtimeMinutes, SOFT_WARNINGS } from './move';

	/**
	 * Okvir „node“ u Postavkama: premještanje na drugi node (mockup svcSettings). Popis nodeova sa slobodnim RAM-om i
	 * oznakom „ne stane“, procjena zastoja, koraci, potvrda upisom imena, pa stranica posla. Premještanje i njegov
	 * pregled traže `node.manage` na klasteru; bez njega se pregled ni ne traži, a na mjestu okvira je „Nemaš pravo“.
	 */
	interface Props {
		service: string;
		/** trenutni node servisa */
		node: string;
	}

	let { service, node }: Props = $props();

	let options = $state<MoveOptions | null>(null);
	let loadError = $state<string | null>(null);
	let target = $state('');
	let open = $state(false);
	let confirmName = $state('');
	let busy = $state(false);
	let error = $state<string | null>(null);

	const candidates = $derived(options?.candidates ?? []);
	const selected = $derived(candidates.find((c) => c.node === target) ?? null);
	const blockers = $derived(selected ? blocking(selected) : []);
	const soft = $derived(
		(selected?.warnings ?? []).filter((w) => SOFT_WARNINGS.includes(w.code)).map((w) => w.message)
	);
	const minutes = $derived(downtimeMinutes(options?.downtimeSeconds));
	const problems = $derived(options?.problems ?? []);
	/** samo ove pažnje korisnik smije odbaciti; nepoznato stanje commita razrješava kontroler */
	const DISMISSABLE = MOVE_ATTENTION_KINDS;
	/** premještanje koje čeka razrješenje: samo administratorska potvrda „riješeno ručno“ */
	const RESOLVABLE = [MOVE_UNKNOWN_KIND, 'move-reconcile-pending', 'move-target-down-pending'];
	let resolveOpen = $state(false);
	let resolveName = $state('');
	let resolveError = $state<string | null>(null);

	function showResolve() {
		resolveName = '';
		resolveError = null;
		resolveOpen = true;
	}

	async function resolve() {
		try {
			await api.resolveMove(service, resolveName);
			resolveOpen = false;
			load(service);
		} catch (e) {
			resolveError = describe(e);
		}
	}
	const guarded = $derived((options?.attention ?? []).some((a) => RESOLVABLE.includes(a.kind)));
	const canOpen = $derived(selected !== null && blockers.length === 0 && problems.length === 0 && !guarded);
	const canMove = $derived(!busy && confirmName === service && canOpen);

	/** redni broj učitavanja: odgovor starijeg zahtjeva (drugi servis, ponovno učitavanje) se odbacuje */
	let loadSeq = 0;

	function load(svc: string) {
		loadError = null;
		const seq = ++loadSeq;
		api.moveOptions(svc).then(
			(o) => {
				if (seq === loadSeq) options = o;
			},
			(e) => {
				if (seq === loadSeq) loadError = describe(e);
			}
		);
	}

	const allowed = $derived(canCluster(session.me, 'node.manage'));
	const readOnly = $derived(viewingAs(session.me));

	$effect(() => {
		options = null;
		if (allowed) load(service);
	});

	async function dismiss() {
		try {
			await api.dismissMoveAttention(service);
			load(service);
		} catch (e) {
			loadError = describe(e);
		}
	}

	function show() {
		confirmName = '';
		error = null;
		open = true;
	}

	function close() {
		if (!busy) open = false;
	}

	async function start() {
		busy = true;
		error = null;
		try {
			const r = await api.moveService(service, target, confirmName);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (open && e.key === 'Escape') close();
	}

	function focusInput(el: HTMLInputElement) {
		el.focus();
	}
</script>

<svelte:window {onkeydown} />

{#if !allowed}
	<Deny perm="node.manage" />
{:else}
	<div class="sh">
		<fieldset class="move">
			<legend>{t('servisPremjestanje.legenda')}</legend>
			<p>
				{t('servisPremjestanje.opis', {
					node,
					podaci: options?.dataBytes != null ? t('servisPremjestanje.podaci', { gb: dataGb(options.dataBytes) }) : ''
				})}
			</p>
			{#if loadError}
				<div class="note bad small" role="alert">{loadError}</div>
			{:else if options && candidates.length === 0}
				<p class="mu small">{t('servisPremjestanje.nema')}</p>
			{:else}
				<select bind:value={target} aria-label={t('servisPremjestanje.odaberi')} disabled={!options}>
					<option value="">{node}</option>
					{#each candidates as c (c.node)}
						<option value={c.node}>{candidateLabel(c)}</option>
					{/each}
				</select>
			{/if}
			{#if options?.note}<div class="note small">{options.note}</div>{/if}
			{#each options?.attention ?? [] as a (a.message)}
				<div class="note bad small att" role="alert">
					<span>{a.message}</span>
					{#if DISMISSABLE.includes(a.kind)}
						<Btn disabled={readOnly} onclick={dismiss}>{t('servisPremjestanje.pregledano')}</Btn>
					{:else if RESOLVABLE.includes(a.kind)}
						<Btn variant="danger" disabled={readOnly} onclick={showResolve}>{t('servisPremjestanje.rijesenoRucno')}</Btn>
					{/if}
				</div>
			{/each}
			{#each problems as p (p.code)}<div class="note bad small" role="alert">{p.message}</div>{/each}
			{#each blockers as b (b)}<div class="note bad small" role="alert">{b}</div>{/each}
			{#each soft as w (w)}<div class="note warn small">{w}</div>{/each}
			<div class="foot">
				<span class="mu small"
					>{minutes != null ? t('servisPremjestanje.zastoj', { min: minutes }) : t('servisPremjestanje.zastojNepoznat')}</span
				>
				<Btn disabled={!canOpen || readOnly} onclick={show}>{t('servisPremjestanje.premjesti')}</Btn>
			</div>
		</fieldset>
	</div>
{/if}

{#if open && selected}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="move-title">
				<h2 id="move-title">{t('servisPremjestanje.naslov', { ime: service, node: selected.node })}</h2>
				<ul class="mu steps">
					<li>{t('servisPremjestanje.korakBackup', { izvor: node })}</li>
					<li>{t('servisPremjestanje.korakKopija', { cilj: selected.node })}</li>
					<li>{t('servisPremjestanje.korakRestore', { cilj: selected.node })}</li>
					<li>{t('servisPremjestanje.korakCaddy', { cilj: selected.node })}</li>
					<li>{t('servisPremjestanje.korakGasenje', { izvor: node })}</li>
				</ul>
				{#if !selected.fits}
					<div class="note warn small" role="alert">
						{(selected.warnings ?? []).find((w) => w.code === 'LOW_RAM')?.message ?? t('servisPremjestanje.neStane')}
					</div>
				{/if}
				{#if (options?.requirements ?? []).length > 0}
					<div class="note info small">
						<b>{t('servisPremjestanje.zahtjevi')}</b>
						<ul class="req">
							{#each options?.requirements ?? [] as r (r)}<li>{r}</li>{/each}
						</ul>
					</div>
				{/if}
				<p class="small">
					{minutes != null ? t('servisPremjestanje.zastoj', { min: minutes }) : t('servisPremjestanje.zastojNepoznat')}.
					{t('servisPremjestanje.povratak', { izvor: node })}
				</p>
				<label class="confirm" for="move-confirm"
					>{t('servisPremjestanje.upisi')} <b>{service}</b> {t('servisPremjestanje.zaPotvrdu')}</label
				>
				<input
					id="move-confirm"
					type="text"
					autocomplete="off"
					spellcheck="false"
					aria-label={t('servisPremjestanje.potvrdaPolje')}
					bind:value={confirmName}
					use:focusInput
				/>
				{#if error}<div class="note bad err" role="alert">{error}</div>{/if}
				<div class="btns">
					<Btn variant="primary" disabled={!canMove} onclick={start}
						>{busy ? t('servisPremjestanje.pokrecem') : t('servisPremjestanje.potvrdi')}</Btn
					>
					<Btn onclick={close}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

{#if resolveOpen}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="resolve-title">
				<h2 id="resolve-title">{t('servisPremjestanje.rijesenoNaslov', { ime: service })}</h2>
				<p class="small">{t('servisPremjestanje.rijesenoOpis')}</p>
				<label class="confirm" for="resolve-confirm"
					>{t('servisPremjestanje.upisi')} <b>{service}</b> {t('servisPremjestanje.zaPotvrdu')}</label
				>
				<input
					id="resolve-confirm"
					type="text"
					autocomplete="off"
					spellcheck="false"
					aria-label={t('servisPremjestanje.rijesenoPolje')}
					bind:value={resolveName}
				/>
				{#if resolveError}<div class="note bad err" role="alert">{resolveError}</div>{/if}
				<div class="btns">
					<Btn variant="danger" disabled={resolveName !== service} onclick={resolve}
						>{t('servisPremjestanje.rijesenoPotvrdi')}</Btn
					>
					<Btn onclick={() => (resolveOpen = false)}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	fieldset.move {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 16px 20px 18px;
		min-width: 0;
		display: grid;
		gap: 10px;
	}

	legend {
		font-weight: 700;
		font-size: 15px;
		padding: 0 10px;
		margin-inline-start: -4px;
		background: var(--white);
	}

	p {
		font-size: 13px;
	}

	select {
		width: 100%;
	}

	.foot {
		display: flex;
		justify-content: space-between;
		align-items: center;
		gap: 12px;
		flex-wrap: wrap;
	}

	.small {
		font-size: 12.5px;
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
		max-width: 560px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
	}

	h2 {
		font: 600 24px/1.1 var(--cond);
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	.steps {
		font-size: 12.5px;
		margin-block: 0 12px;
		margin-inline: 18px 0;
	}

	.confirm {
		display: block;
		margin: 12px 0 6px;
		font-size: 13px;
	}

	.err {
		margin-top: 12px;
	}

	.att {
		display: flex;
		justify-content: space-between;
		align-items: center;
		gap: 10px;
	}

	.req {
		margin-block: 4px 0;
		margin-inline: 18px 0;
	}

	.btns {
		display: flex;
		gap: 12px;
		margin-top: 16px;
		flex-wrap: wrap;
	}
</style>
