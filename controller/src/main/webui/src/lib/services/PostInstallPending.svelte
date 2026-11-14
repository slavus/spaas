<script lang="ts">
	import { goto } from '$app/navigation';
	import { rememberJob } from '../adopt';
	import { can, viewingAs } from '../access';
	import { api, describe } from '../api';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';

	/**
	 * Servis iz predloška čija HTTPS ruta čeka uspješan postInstall (pažnja `post-install-pending`): poruka i ponovno
	 * pokretanje naredbi nakon instalacije; uspjeh uključuje rutu. Kao postavke traži `svc.deploy`.
	 */
	interface Props {
		service: string;
		/** pažnja servisa (`ServiceSummary.attention`) */
		attention: { kind: string; message: string }[];
	}

	let { service, attention }: Props = $props();

	const item = $derived(attention.find((a) => a.kind === 'post-install-pending'));
	let busy = $state(false);
	let error = $state<string | null>(null);

	async function rerun() {
		busy = true;
		error = null;
		try {
			const r = await api.rerunPostInstall(service);
			rememberJob(service, r.jobId);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

{#if item}
	<div class="note bad" role="alert">
		<b>{t('postInstall.naslov')}</b>
		<p>{item.message}</p>
		{#if can(session.me, 'svc.deploy', service)}
			<Btn variant="primary" disabled={busy || viewingAs(session.me)} onclick={rerun}>{t('postInstall.ponovi')}</Btn>
		{/if}
	</div>
	{#if error}<div class="note bad" role="alert">{error}</div>{/if}
{/if}
