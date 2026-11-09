<script lang="ts">
	import { api, describe } from './api';
	import { t } from './i18n/t';
	import Btn from './ui/Btn.svelte';
	import Code from './ui/Code.svelte';

	/** Logovi servisa (docker compose logs) u tamnom bloku; osvježavaju se samo na zahtjev. */
	interface Props {
		service: string;
	}

	let { service }: Props = $props();

	const TAILS = [100, 200, 500, 1000];
	let tail = $state(200);
	let text = $state('');
	let busy = $state(false);
	let error = $state<string | null>(null);

	$effect(() => {
		load(service, tail);
	});

	async function load(svc: string, n: number) {
		busy = true;
		error = null;
		try {
			text = (await api.logs(svc, n)).text;
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

<div class="bar">
	<label for="tail">{t('preuzet.logRedova')}</label>
	<select id="tail" bind:value={tail}>
		{#each TAILS as n (n)}<option value={n}>{n}</option>{/each}
	</select>
	<Btn disabled={busy} onclick={() => load(service, tail)}>{t('preuzet.logOsvjezi')}</Btn>
</div>
{#if error}
	<div class="note bad" role="alert">{error}</div>
{/if}
<Code
	title="docker compose logs --tail {tail}"
	meta={busy ? t('preuzet.logUcitavam') : service}
	text={text || t('preuzet.logPrazno')}
/>

<style>
	.bar {
		display: flex;
		gap: 10px;
		align-items: center;
		margin-bottom: 12px;
	}

	.bar select {
		width: auto;
	}

	.note {
		margin-bottom: 12px;
	}
</style>
