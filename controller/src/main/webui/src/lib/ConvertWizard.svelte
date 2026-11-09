<script lang="ts">
	import { goto } from '$app/navigation';
	import { composeServiceNames, rememberJob } from './adopt';
	import { api, type ConversionPlan, type ConvertRequest } from './api';
	import { t } from './i18n/t';
	import SaveFeedback from './SaveFeedback.svelte';
	import DnsWarning from './services/DnsWarning.svelte';
	import { wizardDomain } from './services/settings';
	import Btn from './ui/Btn.svelte';
	import Code from './ui/Code.svelte';
	import Confirm from './ui/Confirm.svelte';
	import Panel from './ui/Panel.svelte';

	/** Čarobnjak „Uskladi“: domena, izloženi kontejner i port, plan, potvrda i prijelaz na stranicu posla. */
	interface Props {
		service: string;
		baseDomain: string;
		/** izvorne compose datoteke (ime → sadržaj) za ponudu kontejnera */
		sources: Record<string, string>;
		oncancel: () => void;
	}

	let { service, baseDomain, sources, oncancel }: Props = $props();

	const containers = $derived([
		...new Set(Object.values(sources).flatMap((text) => composeServiceNames(text)))
	]);

	let subdomain = $state('');
	let container = $state('');
	let port = $state<number | null>(null);

	let plan = $state<ConversionPlan | null>(null);
	let busy = $state(false);
	let error = $state<unknown>(null);
	let confirm = $state(false);

	/** bez točke poddomena bazne domene, s točkom vlastita domena (kao u čarobnjaku novog servisa) */
	const domain = $derived(wizardDomain(subdomain, baseDomain));

	function request(): ConvertRequest {
		return {
			service,
			domain,
			exposeContainer: container.trim() || null,
			exposePort: typeof port === 'number' && port > 0 ? port : null
		};
	}

	// promjena unosa poništava stari plan, da se ne pokrene nešto drugo od prikazanog
	$effect(() => {
		void subdomain;
		void container;
		void port;
		plan = null;
	});

	async function showPlan() {
		busy = true;
		error = null;
		try {
			plan = await api.convertPlan(request());
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	async function start() {
		confirm = false;
		busy = true;
		error = null;
		try {
			const r = await api.convert(request());
			rememberJob(service, r.jobId);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}
</script>

<Panel legend={t('preuzet.uskladiNaslov', { ime: service })}>
	<div class="form">
		<div class="field">
			<label for="cv-sub">{t('preuzet.poddomena')}<small>{t('preuzet.poddomenaOpis')}</small></label>
			<div class="inl">
				<input id="cv-sub" type="text" autocomplete="off" disabled={busy} bind:value={subdomain} />
				{#if !subdomain.includes('.')}<span>.{baseDomain}</span>{/if}
			</div>
		</div>
		<DnsWarning {domain} />
		<div class="field">
			<label for="cv-ctr">{t('preuzet.kontejner')}<small>{t('preuzet.kontejnerOpis')}</small></label>
			{#if containers.length > 0}
				<select id="cv-ctr" disabled={busy} bind:value={container}>
					<option value="">{t('preuzet.kontejnerAuto')}</option>
					{#each containers as c (c)}<option value={c}>{c}</option>{/each}
				</select>
			{:else}
				<input id="cv-ctr" type="text" autocomplete="off" disabled={busy} bind:value={container} />
			{/if}
		</div>
		<div class="field">
			<label for="cv-port">{t('preuzet.port')}</label>
			<input id="cv-port" type="number" min="1" max="65535" disabled={busy} bind:value={port} />
		</div>
	</div>
	<p class="mu hint">{t('preuzet.izvanBaze', { baza: baseDomain })}</p>
	<div class="btns">
		<Btn variant="dark" disabled={busy} onclick={showPlan}>{busy && !plan ? t('preuzet.planiram') : t('preuzet.plan')}</Btn>
		<Btn onclick={oncancel}>{t('potvrda.odustani')}</Btn>
	</div>
	<SaveFeedback result={null} {error} />

	{#if plan}
		<div class="gm plan">
			<Code title={t('preuzet.planCompose')} meta={plan.domain ?? ''} text={plan.compose} />
			<div class="side">
				{#if plan.inPlace}
					<div class="note">{t('preuzet.naMjestu')}</div>
				{/if}
				<div>
					<h3>{t('preuzet.planVolumeni')}</h3>
					{#each plan.volumeMoves as m, i (i)}<div class="li"><code>{m}</code></div>{:else}<p class="mu">
							{t('otkrivanje.nista')}
						</p>{/each}
				</div>
				<div>
					<h3>{t('preuzet.planPortovi')}</h3>
					{#each plan.originalPorts as p, i (i)}<div class="li"><code>{p}</code></div>{:else}<p class="mu">
							{t('otkrivanje.nista')}
						</p>{/each}
				</div>
				{#if plan.notes.length > 0}
					<div class="note">
						<b>{t('preuzet.planBiljeske')}</b>
						<ul>
							{#each plan.notes as n, i (i)}<li>{n}</li>{/each}
						</ul>
					</div>
				{/if}
				<div class="btns">
					<Btn variant="primary" disabled={busy} onclick={() => (confirm = true)}
						>{t('preuzet.pokreniUskladivanje')}</Btn
					>
				</div>
			</div>
		</div>
	{/if}
</Panel>

<Confirm
	open={confirm}
	message={t('preuzet.potvrda', { ime: service })}
	confirmLabel={t('preuzet.potvrdaDa')}
	onconfirm={start}
	oncancel={() => (confirm = false)}
/>

<style>
	.form {
		max-width: 760px;
	}

	.btns {
		margin: 4px 0 12px;
	}

	.hint {
		max-width: 760px;
		font-size: 12.5px;
		margin: 0 0 10px;
	}

	.plan {
		margin-top: 18px;
	}

	.side {
		display: grid;
		gap: 16px;
		align-content: start;
	}

	h3 {
		font-size: 13px;
		margin-bottom: 4px;
	}

	.li {
		font-size: 12.5px;
		padding: 3px 0;
		border-bottom: 1px dashed var(--soft);
	}
</style>
