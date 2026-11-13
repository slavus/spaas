<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe, type RestorePlanView, type RestoreRequest, type RollbackPlan } from '../api';
	import { when } from '../format';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import JobSteps from '../ui/JobSteps.svelte';

	/**
	 * Vraćanje snimke: opseg, cilj (preko postojećeg ili kao kopija `<servis>-restore`), node kopije i koraci iz
	 * `restore/plan`. Preko postojećeg traži upis imena servisa; pokretanje vodi na stranicu posla.
	 *
	 * Način „povratak“ (`rollback`: commit iz Povijesti): bez izbora opsega i cilja; plan, način i kasniji commitovi
	 * koje povratak poništava dolaze iz `GET /api/history/{id}/rollback`, a potvrda upisom imena je uvijek obavezna.
	 */
	interface Props {
		service: string;
		/** node servisa: zadani node kopije; kopija na drugom nodeu vraća se iz offsite cilja */
		node: string;
		nodes: string[];
		ts: string;
		/** povratak na stanje prije ovog commita (Povijest) umjesto običnog vraćanja */
		rollback?: { commit: string; shortId: string } | null;
		onclose: () => void;
	}

	let { service, node, nodes, ts, rollback = null, onclose }: Props = $props();

	let scope = $state<RestoreRequest['scope']>('all');
	let target = $state<RestoreRequest['target']>('inplace');
	// svjesno samo početna vrijednost: korisnik dalje bira node sam
	// svelte-ignore state_referenced_locally
	let copyNode = $state(node);
	let confirmName = $state('');
	let plan = $state<RestorePlanView | null>(null);
	let rollbackPlan = $state<RollbackPlan | null>(null);
	let planError = $state<string | null>(null);
	let busy = $state(false);
	let error = $state<string | null>(null);

	const nodeChoices = $derived(nodes.includes(node) ? nodes : [node, ...nodes]);
	const request = $derived<RestoreRequest>({ ts, scope, target, copyNode: target === 'copy' ? copyNode : null });
	const canStart = $derived(
		!busy && plan !== null && planError === null && ((!rollback && target === 'copy') || confirmName === service)
	);

	let seq = 0;
	$effect(() => {
		const req = request;
		const back = rollback;
		const mine = ++seq;
		plan = null;
		rollbackPlan = null;
		planError = null;
		error = null;
		(back ? api.rollbackPlan(back.commit) : api.restorePlan(service, req)).then(
			(p) => {
				if (mine !== seq) return;
				plan = p;
				if (back) rollbackPlan = p as RollbackPlan;
			},
			(e) => {
				if (mine === seq) planError = describe(e);
			}
		);
	});

	async function start() {
		busy = true;
		error = null;
		try {
			const body: RestoreRequest = target === 'inplace' ? { ...request, confirmName } : request;
			const r = rollback ? await api.rollback(rollback.commit, confirmName) : await api.restore(service, body);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (e.key === 'Escape') onclose();
	}

	let box = $state<HTMLElement | null>(null);

	function focusable(): HTMLElement[] {
		if (!box) return [];
		return [...box.querySelectorAll<HTMLElement>('button, input, select, textarea, a[href]')].filter(
			(el) => !(el as HTMLButtonElement).disabled && !(el instanceof HTMLInputElement && el.type === 'radio' && !el.checked)
		);
	}

	// fokus ulazi u dijalog (odabrani opseg), a vraća se elementu koji ga je otvorio
	$effect(() => {
		if (!box) return;
		const opener = document.activeElement as HTMLElement | null;
		(box.querySelector<HTMLElement>('input[type=radio]:checked') ?? focusable()[0])?.focus();
		return () => opener?.focus?.();
	});

	/** Tab i Shift+Tab kruže unutar dijaloga. */
	function trap(e: KeyboardEvent) {
		if (e.key !== 'Tab') return;
		const els = focusable();
		if (els.length === 0) return;
		const first = els[0];
		const last = els[els.length - 1];
		const active = document.activeElement;
		if (e.shiftKey && (active === first || !box?.contains(active))) {
			e.preventDefault();
			last.focus();
		} else if (!e.shiftKey && (active === last || !box?.contains(active))) {
			e.preventDefault();
			first.focus();
		}
	}

	const scopes = ['all', 'db', 'files'] as const;
	const targets = ['inplace', 'copy'] as const;
</script>

<svelte:window {onkeydown} />

<div class="scrim">
	<div class="sh wrap">
		<!-- svelte-ignore a11y_no_noninteractive_element_interactions -->
		<div class="box" role="dialog" aria-modal="true" aria-labelledby="restore-title" tabindex="-1" bind:this={box} onkeydown={trap}>
			<div class="hd">
				<h2 id="restore-title">
					{rollback
						? t('vracanje.povratak.naslov', { ime: service, commit: rollback.shortId })
						: t('vracanje.naslov', { ime: service })}
				</h2>
				<button type="button" class="x" aria-label={t('potvrda.odustani')} onclick={onclose}>×</button>
			</div>
			<p class="mu lead">{t('vracanje.snimka')} <b><time datetime={ts}>{when(ts)}</time></b> <code>{ts}</code></p>

			{#if rollback}
				<div class="field">
					<span class="flabel">{t('vracanje.povratak.nacin')}</span>
					<div>{rollbackPlan ? t(`vracanje.povratak.nacini.${rollbackPlan.method}`) : '…'}</div>
				</div>
				{#if rollbackPlan}
					{#if rollbackPlan.laterCommits.length > 0}
						<div class="note warn later">
							<p>{t('vracanje.povratak.kasniji')}</p>
							<ul>
								{#each rollbackPlan.laterCommits as c (c.id)}
									<li><code>{c.shortId}</code> {c.message} <span class="mu">({when(c.time)}, {c.author})</span></li>
								{/each}
							</ul>
						</div>
					{:else}
						<p class="mu later">{t('vracanje.povratak.nemaKasnijih')}</p>
					{/if}
				{/if}
			{:else}
			<div class="field">
				<span class="flabel">{t('vracanje.opseg')}</span>
				<div class="radio" role="radiogroup" aria-label={t('vracanje.opseg')}>
					{#each scopes as s (s)}
						<label><input type="radio" name="rs-scope" value={s} bind:group={scope} />{t(`vracanje.opsezi.${s}`)}</label>
					{/each}
				</div>
			</div>
			<div class="field">
				<span class="flabel">{t('vracanje.cilj')}</span>
				<div class="radio" role="radiogroup" aria-label={t('vracanje.cilj')}>
					{#each targets as c (c)}
						<label
							><input type="radio" name="rs-target" value={c} bind:group={target} />{c === 'copy'
								? t('vracanje.kaoKopija')
								: t('vracanje.prekoPostojeceg')}</label
						>
					{/each}
				</div>
			</div>
			{#if target === 'copy'}
				<div class="field">
					<label for="rs-node">{t('vracanje.nodeKopije')}<small>{t('vracanje.nodeKopijeOpis', { ime: service })}</small></label>
					<div>
						<select id="rs-node" aria-label={t('vracanje.nodeKopije')} bind:value={copyNode}>
							{#each nodeChoices as n (n)}
								<option value={n}>{n}{n === node ? ` ${t('vracanje.nodeServisa')}` : ''}</option>
							{/each}
						</select>
						{#if copyNode !== node}<p class="mu other">{t('vracanje.drugiNode')}</p>{/if}
					</div>
				</div>
			{/if}
			{/if}

			<h3>{t('vracanje.koraci')}</h3>
			{#if planError}
				<div class="note bad" role="alert">{planError}</div>
			{:else if plan}
				<JobSteps steps={plan.steps.map((name) => ({ name, status: 'pending' }))} />
				{#if plan.warnings.length > 0}
					<div class="note warn">
						<ul>
							{#each plan.warnings as w, i (i)}<li>{w}</li>{/each}
						</ul>
					</div>
				{/if}
			{:else}
				<p class="mu">{t('vracanje.racunam')}</p>
			{/if}

			{#if rollback || target === 'inplace'}
				<label class="confirm" for="rs-confirm"
					>{t('vracanje.potvrdaUpisi')} <b>{service}</b>
					{rollback ? t('vracanje.povratak.potvrdaZa') : t('vracanje.potvrdaZa')}</label
				>
				<input
					id="rs-confirm"
					type="text"
					autocomplete="off"
					spellcheck="false"
					aria-label={t('vracanje.potvrdaPolje')}
					bind:value={confirmName}
				/>
			{/if}

			{#if error}<div class="note bad err-box" role="alert">{error}</div>{/if}

			<div class="btns foot">
				<Btn variant="primary" disabled={!canStart} onclick={start}
					>{busy ? t('vracanje.pokrecem') : t('vracanje.vrati')}</Btn
				>
				<Btn onclick={onclose}>{t('potvrda.odustani')}</Btn>
			</div>
		</div>
	</div>
</div>

<style>
	.other {
		font-size: 12px;
		margin-top: 6px;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 50;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
		overflow: auto;
	}

	.wrap {
		max-width: 680px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
		max-height: calc(100vh - 40px);
		overflow: auto;
	}

	.hd {
		display: flex;
		justify-content: space-between;
		align-items: baseline;
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	h2 {
		font: 600 26px/1.1 var(--cond);
	}

	.x {
		background: none;
		border: 0;
		font-size: 22px;
		line-height: 1;
		cursor: pointer;
		color: var(--mu);
	}

	.x:hover {
		color: var(--ink);
	}

	.lead {
		font-size: 13px;
		margin-bottom: 4px;
	}

	.lead b {
		color: var(--ink);
	}

	.lead code {
		font-size: 11.5px;
		margin-inline-start: 6px;
	}

	.field {
		grid-template-columns: 150px 1fr;
	}

	.flabel {
		font-weight: 500;
	}

	h3 {
		font-size: 14px;
		margin: 16px 0 4px;
	}

	.note.warn {
		margin-top: 10px;
		font-size: 12.5px;
	}

	.note.warn ul {
		margin-block: 0;
		margin-inline: 18px 0;
	}

	.confirm {
		display: block;
		margin: 16px 0 6px;
		font-size: 13px;
	}

	.later {
		margin-top: 10px;
		font-size: 12.5px;
	}

	.later ul {
		margin-block: 4px 0;
		margin-inline: 18px 0;
	}

	.err-box {
		margin-top: 14px;
	}

	.foot {
		margin-top: 18px;
	}
</style>
