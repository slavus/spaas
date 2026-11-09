<script lang="ts">
	import { api, describe } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/** Drift servisa: razlika gita i noda s akcijama iz DriftResource (accept = novi commit, overwrite = primjena gita). */
	interface Props {
		service: string;
		diff: string;
		/** nakon uspješne akcije; roditelj ponovno učitava servis */
		onresolved: () => void | Promise<void>;
	}

	let { service, diff, onresolved }: Props = $props();

	let busy = $state(false);
	let confirm = $state(false);
	let message = $state<string | null>(null);
	let error = $state<string | null>(null);

	async function run(action: () => Promise<string>) {
		busy = true;
		message = null;
		error = null;
		try {
			message = await action();
			await onresolved();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	const accept = () =>
		run(async () => t('driftBanner.prihvaceno', { commit: short((await api.acceptDrift(service)).commit) }));

	function overwrite() {
		confirm = false;
		return run(async () => {
			await api.overwriteDrift(service);
			return t('driftBanner.pregazeno');
		});
	}
</script>

<div class="note bad drift" role="alert">
	<b>{t('driftBanner.naslov')}</b>
	<p>{t('driftBanner.opis')}</p>
	<Code title={t('driftBanner.naslov')} text={diff} diff />
	<div class="btns">
		<Btn variant="primary" disabled={busy} onclick={accept}>{t('driftBanner.prihvati')}</Btn>
		<Btn variant="danger" disabled={busy} onclick={() => (confirm = true)}>{t('driftBanner.pregazi')}</Btn>
	</div>
	{#if message}<p class="ok">{message}</p>{/if}
	{#if error}<p class="err" role="alert">{error}</p>{/if}
</div>

<Confirm
	open={confirm}
	message={t('driftBanner.pregaziPotvrda', { ime: service })}
	confirmLabel={t('driftBanner.pregaziDa')}
	onconfirm={overwrite}
	oncancel={() => (confirm = false)}
/>

<style>
	.drift {
		margin-bottom: 18px;
		display: grid;
		gap: 10px;
	}

	.drift p {
		margin: 0;
	}
</style>
