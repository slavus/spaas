<script lang="ts">
	import { api, describe, type WebhookStatus } from '#lib/api.ts';
	import { short, when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import { copyText } from '#lib/nodes/nodes.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import { session } from '#lib/session.svelte.ts';
	import { deliveryLabel, webhookUrl } from '#lib/webhook.ts';

	/** Webhook za push u repo: URL, tajna (prikazuje se samo jednom) i zadnje isporuke. */
	const url = $derived(webhookUrl(session.status?.baseDomain, location.origin));

	let status = $state<WebhookStatus | null>(null);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	/** tekst nove tajne; samo do napuštanja stranice, nikad se ponovno ne dohvaća */
	let secret = $state<string | null>(null);
	let busy = $state(false);
	let copied = $state<string | null>(null);
	let confirmRotate = $state(false);
	let confirmDisable = $state(false);

	$effect(() => {
		load();
	});

	async function load() {
		try {
			status = await api.webhook();
		} catch (e) {
			error = describe(e);
		}
	}

	async function rotate() {
		confirmRotate = false;
		busy = true;
		error = null;
		message = null;
		secret = null;
		try {
			const r = await api.rotateWebhookSecret();
			secret = r.secret;
			message = t('webhook.spremljeno', { commit: short(r.commit) });
			toast(message);
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function disable() {
		confirmDisable = false;
		busy = true;
		error = null;
		message = null;
		secret = null;
		try {
			const r = await api.disableWebhook();
			if (r) message = t('webhook.iskljuceno', { commit: short(r.commit) });
			await load();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function copy(text: string) {
		copied = (await copyText(text)) ? t('webhook.kopirano') : t('webhook.kopiranjeNeRadi');
	}
</script>

<div class="wh">
	<h3 class="s">{t('webhook.naslov')}</h3>
	<p class="mu intro">{t('webhook.opis')}</p>

	<div class="field">
		<span class="lbl">{t('webhook.url')}</span>
		<div class="row">
			<code class="val">{url}</code>
			<button type="button" class="link" onclick={() => copy(url)}>{t('webhook.kopiraj')}</button>
		</div>
	</div>

	{#if status}
		<div class="field">
			<span class="lbl">{t('webhook.stanje')}</span>
			<div class="row">
				{#if status.enabled}
					<Chip variant="ok">{t('webhook.ukljucen')}</Chip>
				{:else}
					<span class="mu">{t('webhook.iskljucen')}</span>
				{/if}
			</div>
		</div>

		{#if secret}
			<div class="field">
				<span class="lbl">{t('webhook.tajna')}</span>
				<div>
					<div class="row">
						<code class="val secret">{secret}</code>
						<button type="button" class="link" onclick={() => secret && copy(secret)}>{t('webhook.kopiraj')}</button>
					</div>
					<div class="note once" role="status">{t('webhook.jednom')}</div>
				</div>
			</div>
		{/if}

		{#if status.error}
			<div class="note bad msg" role="alert">{t('webhook.greska', { poruka: status.error })}</div>
		{/if}

		{#each [{ label: t('webhook.zadnjaPrihvacena'), d: status.lastAccepted }, { label: t('webhook.zadnjaOdbijena'), d: status.lastRejected }] as row (row.label)}
			<div class="field">
				<span class="lbl">{row.label}</span>
				<div class="row">
					{#if row.d}
						<span>{when(row.d.at)} · {deliveryLabel(row.d.result)}</span>
					{:else}
						<span class="mu">{t('webhook.nikad')}</span>
					{/if}
				</div>
			</div>
		{/each}

		<div class="btns">
			{#if status.enabled}
				<Btn variant="dark" disabled={busy} onclick={() => (confirmRotate = true)}>{t('webhook.zamijeni')}</Btn>
				<Btn variant="danger" disabled={busy} onclick={() => (confirmDisable = true)}>{t('webhook.iskljuci')}</Btn>
			{:else}
				<Btn variant="dark" disabled={busy} onclick={rotate}>{t('webhook.generiraj')}</Btn>
			{/if}
		</div>
	{/if}

	{#if copied}<div class="mu msg" role="status">{copied}</div>{/if}
	{#if message}<div class="note info msg" role="status">{message}</div>{/if}
	{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
</div>

<Confirm
	open={confirmRotate}
	message={t('webhook.zamjenaPotvrda')}
	confirmLabel={t('webhook.zamjenaDa')}
	onconfirm={rotate}
	oncancel={() => (confirmRotate = false)}
/>
<Confirm
	open={confirmDisable}
	message={t('webhook.iskljuciPotvrda')}
	confirmLabel={t('webhook.iskljuciDa')}
	onconfirm={disable}
	oncancel={() => (confirmDisable = false)}
/>

<style>
	.wh {
		max-width: 760px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 8px;
	}

	.intro {
		font-size: 12.5px;
		margin-bottom: 16px;
	}

	.field {
		display: grid;
		grid-template-columns: 140px 1fr;
		gap: 12px;
		align-items: baseline;
		margin-bottom: 12px;
	}

	.lbl {
		font-size: 12.5px;
		color: var(--mu);
	}

	.row {
		display: flex;
		gap: 12px;
		align-items: baseline;
		flex-wrap: wrap;
	}

	.val {
		font-size: 12.5px;
		word-break: break-all;
	}

	.secret {
		font-weight: 600;
	}

	.once {
		margin-top: 8px;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
	}

	.btns {
		display: flex;
		gap: 8px;
		margin-top: 16px;
	}

	.msg {
		margin-top: 14px;
	}

	@media (max-width: 640px) {
		.field {
			grid-template-columns: 1fr;
			gap: 4px;
		}
	}
</style>
