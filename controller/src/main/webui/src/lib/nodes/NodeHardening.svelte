<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe, type HardeningRequest, type HardeningStep, type HardeningView } from '../api';
	import { when } from '../format';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import { portal } from '../ui/portal';
	import { portKey } from './nodes';

	/**
	 * Postupno ojačavanje preuzetog servera (Task 7): koraci redom, svaki uz potvrdu s popisom rizika. Za vatrozid deny
	 * potvrđuju se portovi iz revizije (sshd je uvijek otvoren); preskakanje i povratak također traže potvrdu.
	 */
	interface Props {
		node: string;
	}

	let { node }: Props = $props();

	let view = $state<HardeningView | null>(null);
	let error = $state<string | null>(null);
	let busy = $state(false);

	let running = $state<HardeningStep | null>(null);
	let ports = $state<string[]>([]);
	let confirmSelinux = $state(false);
	let confirmDockerRestart = $state(false);
	let confirmRuntimeToPermanent = $state(false);
	let skipping = $state<HardeningStep | null>(null);
	let reverting = $state<HardeningStep | null>(null);

	const audit = $derived(view?.steps.find((s) => s.id === 'firewall-audit') ?? null);
	const auditPorts = $derived(audit?.audit ?? []);
	/** odznačeni portovi koje koristi pokrenut proces ili kontejner: zatvaranje traži dodatnu potvrdu */
	const closingLive = $derived(
		running?.id === 'firewall-deny'
			? auditPorts.filter((p) => !p.ssh && !p.stopped && !ports.includes(portKey(p))).map(portKey)
			: []
	);
	let confirmClose = $state(false);
	const canStart = $derived(closingLive.length === 0 || confirmClose);

	/**
	 * Povratak (kontroler dopušta za svaki korak koji nije `todo`): napravljen, preskočen, ili prekinut usred promjene
	 * uz kopiju na nodeu; korak u tijeku bez kopije još radi i ne vraća se.
	 */
	function canRevert(s: HardeningStep): boolean {
		return s.state === 'done' || s.state === 'skipped' || (s.state === 'running' && s.backup !== null);
	}
	const marks: Record<string, { m: string; cls: string }> = {
		done: { m: '[x]', cls: 'ok-t' },
		skipped: { m: '[-]', cls: 'mu' },
		running: { m: '[>]', cls: 'now' },
		todo: { m: '[ ]', cls: 'mu' }
	};

	$effect(() => {
		load(node);
	});

	async function load(n: string) {
		error = null;
		try {
			view = await api.hardening(n);
		} catch (e) {
			error = describe(e);
		}
	}

	function open(s: HardeningStep) {
		running = s;
		ports = auditPorts.map(portKey);
		confirmSelinux = false;
		confirmDockerRestart = false;
		confirmRuntimeToPermanent = false;
		confirmClose = false;
	}

	function togglePort(key: string, on: boolean) {
		const set = new Set(ports);
		if (on) set.add(key);
		else set.delete(key);
		ports = auditPorts.map(portKey).filter((k) => set.has(k));
	}

	async function start() {
		const s = running;
		if (!s || !canStart) return;
		const req: HardeningRequest = { confirm: true };
		if (s.id === 'firewall-deny') req.ports = ports;
		if (s.id === 'firewall-deny' && confirmDockerRestart) req.confirmDockerRestart = true;
		if (s.id === 'profile' && confirmSelinux) req.confirmSelinux = true;
		if (s.id === 'firewall-audit' && confirmRuntimeToPermanent) req.confirmRuntimeToPermanent = true;
		running = null;
		await act(() => api.hardeningRun(node, s.id, req));
	}

	async function act(call: () => Promise<{ jobId: string }>) {
		busy = true;
		error = null;
		try {
			const r = await call();
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function skip() {
		const s = skipping;
		skipping = null;
		if (!s) return;
		busy = true;
		error = null;
		try {
			view = await api.hardeningSkip(node, s.id);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function revert() {
		const s = reverting;
		reverting = null;
		if (s) await act(() => api.hardeningRevert(node, s.id));
	}

	function onkeydown(e: KeyboardEvent) {
		if (e.key === 'Escape' && running) running = null;
	}
</script>

<svelte:window {onkeydown} />

<p class="mu intro">{t('ojacavanje.opis')}</p>
{#if error}<div class="note bad" role="alert">{error}</div>{/if}

{#if view}
	<ol class="hs">
		{#each view.steps as s, i (s.id)}
			{@const m = marks[s.state] ?? marks.todo}
			<li class="st {s.state}">
				<span class="mk {m.cls}">{m.m}</span>
				<div class="main">
					<div class="hd">
						<b>{i + 1}. {s.title}</b>
						<Chip variant={s.state === 'done' ? 'ok' : s.state === 'running' ? 'primary' : 'ghost'}
							>{t(`ojacavanje.stanje.${s.state}`)}</Chip
						>
						{#if s.updatedAt}<span class="mu small">{when(s.updatedAt)}</span>{/if}
					</div>
					{#if s.requires.length > 0}<div class="mu small">{t('ojacavanje.treba', { koraci: s.requires.join(', ') })}</div>{/if}
					{#if s.blockedBy && s.state === 'todo'}<div class="blocked small">{s.blockedBy}</div>{/if}
					{#if s.detail}<div class="small">{s.detail}</div>{/if}
					{#if s.backup}<div class="mu small">{t('ojacavanje.kopija', { put: s.backup })}</div>{/if}
					{#if s.id === 'firewall-audit' && s.state === 'done'}
						{#if auditPorts.length === 0}
							<p class="mu small">{t('ojacavanje.revizijaPrazna')}</p>
						{:else}
							<table class="tight ports">
								<tbody>
									{#each auditPorts as p (portKey(p))}
										<tr>
											<td><code>{portKey(p)}</code></td>
											<td class="mu">{p.sources.join(', ')}</td>
											<td>
												{#if p.ssh}<Chip variant="ghost">{t('ojacavanje.portSsh')}</Chip>{/if}
												{#if p.stopped}<Chip variant="ghost">{t('ojacavanje.portZaustavljen')}</Chip>{/if}
											</td>
										</tr>
									{/each}
								</tbody>
							</table>
						{/if}
						{#if (s.auditWarnings ?? []).length > 0}
							<div class="note small">
								<b>{t('ojacavanje.revizijaUpozorenja')}</b>
								<ul>{#each s.auditWarnings ?? [] as w, k (k)}<li>{w}</li>{/each}</ul>
							</div>
						{/if}
					{/if}
					{#if s.allowed && s.allowed.length > 0}
						<div class="mu small">{t('ojacavanje.dopusteno', { portovi: s.allowed.join(', ') })}</div>
					{/if}
				</div>
				<div class="acts">
					{#if s.state === 'todo' && s.ready}
						<Btn variant="primary" disabled={busy} onclick={() => open(s)}>{t('ojacavanje.pokreni')}</Btn>
					{:else if s.id === 'firewall-audit' && s.state === 'done' && view.steps.find((x) => x.id === 'firewall-deny')?.state === 'todo'}
						<Btn disabled={busy} onclick={() => open(s)}>{t('ojacavanje.ponovi')}</Btn>
					{/if}
					{#if s.state === 'todo' && s.skippable}
						<button type="button" class="link" disabled={busy} onclick={() => (skipping = s)}>{t('ojacavanje.preskoci')}</button>
					{/if}
					{#if canRevert(s)}
						<button type="button" class="link" disabled={busy} onclick={() => (reverting = s)}>{t('ojacavanje.vrati')}</button>
					{/if}
				</div>
			</li>
		{/each}
	</ol>
{/if}

{#if running}
	<div class="scrim" use:portal>
		<div class="sh dlg">
			<div class="box" role="alertdialog" aria-modal="true" aria-labelledby="hd-title">
				<h2 id="hd-title">{t('ojacavanje.potvrdaNaslov', { korak: running.title, node })}</h2>
				<h3>{t('ojacavanje.rizici')}</h3>
				<ul class="risks">
					{#each running.risks as r, k (k)}<li>{r}</li>{/each}
				</ul>
				{#if running.id === 'firewall-deny'}
					<h3>{t('ojacavanje.portovi')}</h3>
					<p class="mu small">{t('ojacavanje.portoviOpis')}</p>
					<div class="plist">
						{#each auditPorts as p (portKey(p))}
							{@const key = portKey(p)}
							<label class="prow" class:closing={closingLive.includes(key)}>
								<input
									type="checkbox"
									checked={p.ssh || ports.includes(key)}
									disabled={p.ssh}
									onchange={(e) => togglePort(key, e.currentTarget.checked)}
								/>
								<code>{key}</code>
								<span class="mu">{p.sources.join(', ')}{p.ssh ? ` · ${t('ojacavanje.portSsh')}` : ''}{p.stopped
										? ` · ${t('ojacavanje.portZaustavljen')}`
										: ''}</span>
							</label>
						{:else}
							<p class="mu small">{t('ojacavanje.revizijaPrazna')}</p>
						{/each}
					</div>
					{#if (audit?.auditWarnings ?? []).length > 0}
						<div class="note small">
							<b>{t('ojacavanje.revizijaUpozorenja')}</b>
							<ul>{#each audit?.auditWarnings ?? [] as w, k (k)}<li>{w}</li>{/each}</ul>
						</div>
					{/if}
					{#if closingLive.length > 0}
						<div class="note bad small" role="alert">
							<b>{t('ojacavanje.zatvaraUpotrebu', { portovi: closingLive.join(', ') })}</b>
							<label class="check"
								><input type="checkbox" bind:checked={confirmClose} /> {t('ojacavanje.potvrdaZatvaranja')}</label
							>
						</div>
					{/if}
					<label class="check"><input type="checkbox" bind:checked={confirmDockerRestart} /> {t('ojacavanje.potvrdaDocker')}</label>
				{:else if running.id === 'profile'}
					<label class="check"><input type="checkbox" bind:checked={confirmSelinux} /> {t('ojacavanje.potvrdaSelinux')}</label>
				{:else if running.id === 'firewall-audit'}
					<label class="check"
						><input type="checkbox" bind:checked={confirmRuntimeToPermanent} /> {t('ojacavanje.potvrdaRuntime')}</label
					>
				{/if}
				<div class="btns">
					<Btn variant="danger" disabled={!canStart} onclick={start}>{t('ojacavanje.potvrdaDa')}</Btn>
					<Btn onclick={() => (running = null)}>{t('ojacavanje.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<Confirm
	open={skipping !== null}
	message={skipping ? t('ojacavanje.potvrdaPreskoci', { korak: skipping.title, node }) : ''}
	confirmLabel={t('ojacavanje.potvrdaPreskociDa')}
	onconfirm={skip}
	oncancel={() => (skipping = null)}
/>
<Confirm
	open={reverting !== null}
	message={reverting ? t('ojacavanje.potvrdaVrati', { korak: reverting.title, node }) : ''}
	confirmLabel={t('ojacavanje.potvrdaVratiDa')}
	onconfirm={revert}
	oncancel={() => (reverting = null)}
/>

<style>
	.intro {
		font-size: 12.5px;
		max-width: 860px;
		margin-bottom: 16px;
	}

	.hs {
		list-style: none;
	}

	.st {
		display: grid;
		grid-template-columns: 34px 1fr auto;
		gap: 10px;
		padding: 14px 0;
		border-bottom: 1px dashed var(--soft);
	}

	.st:last-child {
		border-bottom: 0;
	}

	.st.done .hd b {
		color: var(--ink);
	}

	.mk {
		font-size: 13px;
		padding-top: 2px;
	}

	.mk.now {
		color: var(--or);
	}

	.hd {
		display: flex;
		gap: 10px;
		align-items: center;
		flex-wrap: wrap;
		font-size: 13.5px;
	}

	.hd b {
		font-weight: 600;
	}

	.main {
		display: grid;
		gap: 4px;
		min-width: 0;
	}

	.small {
		font-size: 12px;
	}

	.blocked {
		color: var(--or2);
	}

	.ports {
		margin-top: 6px;
		max-width: 720px;
	}

	.ports code,
	.prow code {
		white-space: nowrap;
	}

	.acts {
		display: flex;
		gap: 14px;
		align-items: flex-start;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
		padding-top: 8px;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 40;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: start center;
		padding: 8vh 20px 20px;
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
		gap: 8px;
	}

	.box h2 {
		font: 600 24px/1.15 var(--cond);
	}

	.box h3 {
		font-size: 13px;
		margin-top: 6px;
	}

	.risks {
		margin-inline-start: 18px;
		font-size: 12.5px;
		display: grid;
		gap: 4px;
	}

	.plist {
		border: 2px solid var(--ink);
		background: #fff;
		max-height: 220px;
		overflow: auto;
	}

	.prow {
		display: grid;
		grid-template-columns: 22px 130px 1fr;
		gap: 6px;
		align-items: center;
		padding: 6px 10px;
		border-bottom: 1px dashed var(--soft);
		font-size: 12.5px;
		cursor: pointer;
	}

	.prow.closing {
		background: repeating-linear-gradient(135deg, #fdecec 0 8px, #fadede 8px 16px);
		color: var(--err);
	}

	.prow:last-child {
		border-bottom: 0;
	}

	.prow input {
		accent-color: var(--ink);
	}

	.box .btns {
		margin-top: 10px;
	}
</style>
