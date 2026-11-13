<script lang="ts">
	import { goto } from '$app/navigation';
	import { can, viewingAs } from '#lib/access.ts';
	import { api, describe } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';

	/**
	 * „Backup sada“ u zaglavlju: pokreće posao i prelazi na njega; zauzet node (409 NODE_BUSY) ostaje poruka.
	 * Samo uz `svc.backup` na servisu; u načinu „prikaži kao“ onemogućen.
	 */
	interface Props {
		service: string;
	}

	let { service }: Props = $props();

	let busy = $state(false);
	let error = $state<string | null>(null);

	async function run() {
		busy = true;
		error = null;
		try {
			const r = await api.runBackup(service);
			toast(t('toast.backupPokrenut', { ime: service }));
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

{#if can(session.me, 'svc.backup', service)}
	<Btn disabled={busy || viewingAs(session.me)} onclick={run}>{t('backup.sada')}</Btn>
	{#if error}<span class="note bad err" role="alert">{error}</span>{/if}
{/if}

<style>
	.err {
		margin-inline-start: 10px;
		display: inline-block;
	}
</style>
