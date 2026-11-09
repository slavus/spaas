<script lang="ts">
	import { goto } from '$app/navigation';
	import { api, describe } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import Btn from '#lib/ui/Btn.svelte';

	/** „Backup sada“ u zaglavlju: pokreće posao i prelazi na njega; zauzet node (409 NODE_BUSY) ostaje poruka. */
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
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

<Btn disabled={busy} onclick={run}>{t('backup.sada')}</Btn>
{#if error}<span class="note bad err" role="alert">{error}</span>{/if}

<style>
	.err {
		margin-left: 10px;
		display: inline-block;
	}
</style>
