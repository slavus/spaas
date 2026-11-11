<script lang="ts">
	import { goto } from '$app/navigation';
	import { can, viewingAs } from '../access';
	import { api, describe } from '../api';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Confirm from '../ui/Confirm.svelte';

	/**
	 * Otpuštanje preuzetog servisa koji nije usklađen: servis izlazi iz gita (i spaasa), a izvorni compose projekt na
	 * nodeu radi dalje netaknut. Kao brisanje traži `svc.delete`.
	 */
	interface Props {
		service: string;
		/** izvorni compose projekt */
		project: string;
	}

	let { service, project }: Props = $props();

	let confirm = $state(false);
	let busy = $state(false);
	let error = $state<string | null>(null);

	async function release() {
		confirm = false;
		busy = true;
		error = null;
		try {
			await api.releaseService(service);
			await goto('/services');
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

{#if can(session.me, 'svc.delete', service)}
	<p class="mu desc">{t('servisOtpustanje.opis')}</p>
	<div class="btns">
		<Btn disabled={busy || viewingAs(session.me)} onclick={() => (confirm = true)}>{t('servisOtpustanje.otpusti')}</Btn>
	</div>
	{#if error}<div class="note bad" role="alert">{error}</div>{/if}
{/if}

<Confirm
	open={confirm}
	message={t('servisOtpustanje.poruka', { ime: service, projekt: project })}
	confirmLabel={t('servisOtpustanje.potvrdi')}
	onconfirm={release}
	oncancel={() => (confirm = false)}
/>
