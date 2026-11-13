<script lang="ts">
	import { onMount } from 'svelte';
	import { can, viewingAs } from '#lib/access.ts';
	import { api, describe, type ActionResult, type ContainerState } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	interface Props {
		service: string;
		/** usklađivanje u tijeku: akcije bi dirale izvorni projekt (kontroler ih i odbija) */
		disabled?: boolean;
		/** razlog zauzeća servisa (posao, čuvar): start, stop i restart nisu dostupni (kontroler ih odbija s 409) */
		busyReason?: string | null;
	}

	let { service, disabled: disabledProp = false, busyReason = null }: Props = $props();
	/** start, stop i restart traže `svc.control`; stanje kontejnera vidi svatko tko vidi servis */
	const allowed = $derived(can(session.me, 'svc.control', service));
	const disabled = $derived(disabledProp || !!busyReason || viewingAs(session.me));

	let states = $state<ContainerState[] | null>(null);
	let stateError = $state<string | null>(null);
	let busy = $state<string | null>(null);
	let result = $state<{ label: string; r: ActionResult } | null>(null);
	let error = $state<string | null>(null);
	let confirm = $state<'stop' | 'restart' | null>(null);

	const running = $derived(states?.filter((c) => c.state === 'running').length ?? 0);
	const total = $derived(states?.length ?? 0);
	const unhealthy = $derived(states?.filter((c) => c.health === 'unhealthy').length ?? 0);

	const summary = $derived.by(() => {
		if (stateError) return { cls: 'unk', text: t('akcije.stanjeNepoznato') };
		if (states === null) return { cls: 'unk', text: t('akcije.ucitavam') };
		if (total === 0) return { cls: 'off', text: t('akcije.nemaKontejnera') };
		if (running === 0) return { cls: 'off', text: t('akcije.zaustavljen') };
		if (running < total) return { cls: 'part', text: t('akcije.djelomicno', { n: running, m: total }) };
		if (unhealthy > 0) return { cls: 'part', text: t('akcije.nezdrav', { n: unhealthy }) };
		return { cls: 'on', text: t('akcije.radi', { n: running }) };
	});

	async function refresh() {
		try {
			const list = await api.containerStates(service);
			if (!Array.isArray(list)) throw new Error(t('akcije.stanjeNepoznato'));
			states = list;
			stateError = null;
		} catch (e) {
			stateError = describe(e);
		}
	}

	async function run(action: 'start' | 'stop' | 'restart') {
		const label = t(`akcije.${action}`);
		busy = label;
		result = null;
		error = null;
		try {
			result = { label, r: await api.action(service, action) };
			// uspjeh je kratka obavijest; neuspjeh ostaje ispod gumba s ispisom naredbe
			if (result.r.ok) toast(t('akcije.gotovo', { akcija: label }), service);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = null;
			await refresh();
		}
	}

	onMount(refresh);
</script>

{#if busyReason}
	<p class="mu msg" role="status" data-testid="controls-busy">{t('akcije.zauzet', { razlog: busyReason })}</p>
{/if}
<div class="ctl" data-testid="service-controls">
	<span class="st {summary.cls}" title={states?.map((c) => `${c.name}: ${c.state}${c.health ? ' (' + c.health + ')' : ''}`).join('\n')}>
		<i></i>{summary.text}
	</span>
	{#if allowed}
		<Btn disabled={disabled || !!busy || states === null || (total > 0 && running === total)} onclick={() => run('start')}>{t('akcije.start')}</Btn>
		<Btn disabled={disabled || !!busy || running === 0} onclick={() => (confirm = 'restart')}>{t('akcije.restart')}</Btn>
		<Btn variant="danger" disabled={disabled || !!busy || running === 0} onclick={() => (confirm = 'stop')}
			>{t('akcije.stop')}</Btn
		>
	{/if}
</div>

{#if busy}
	<p class="mu msg" role="status">{t('akcije.radim', { akcija: busy })}</p>
{:else if error}
	<div class="note bad msg" role="alert">{error}</div>
{:else if result && !result.r.ok}
	<div class="note bad msg" role="alert">
		<b>{t('akcije.palo', { akcija: result.label })}</b>
		<pre>{result.r.output}</pre>
	</div>
{/if}

<Confirm
	open={confirm === 'restart'}
	message={t('akcije.restartPotvrda', { ime: service })}
	confirmLabel={t('akcije.restartDa')}
	onconfirm={() => {
		confirm = null;
		run('restart');
	}}
	oncancel={() => (confirm = null)}
/>
<Confirm
	open={confirm === 'stop'}
	message={t('akcije.stopPotvrda', { ime: service })}
	confirmLabel={t('akcije.stopDa')}
	onconfirm={() => {
		confirm = null;
		run('stop');
	}}
	oncancel={() => (confirm = null)}
/>

<style>
	.ctl {
		display: flex;
		gap: 8px;
		align-items: center;
		flex-wrap: wrap;
	}
	.st {
		display: inline-flex;
		align-items: center;
		gap: 6px;
		font-size: 12.5px;
		margin-inline-end: 6px;
	}
	.st i {
		width: 9px;
		height: 9px;
		display: inline-block;
		background: var(--soft);
	}
	.st.on i {
		background: var(--ok);
	}
	.st.part i {
		background: var(--hi);
	}
	.st.off i {
		background: var(--err);
	}
	.msg {
		margin-top: 10px;
	}
	pre {
		white-space: pre-wrap;
		word-break: break-word;
		font-size: 12px;
		margin-top: 6px;
	}
</style>
