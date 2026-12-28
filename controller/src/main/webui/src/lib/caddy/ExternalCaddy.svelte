<script lang="ts">
	import { untrack } from 'svelte';
	import { goto } from '$app/navigation';
	import { api, type ExternalCaddyCheck, type ExternalCaddyView } from '#lib/api.ts';
	import { viewingAs } from '#lib/access.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Led from '#lib/ui/Led.svelte';

	/**
	 * Korisnikov Caddy uz spaas (`caddy.mode: external`). `setup`: uvjeti s isječcima i uključivanje (dijalog
	 * otkrivanja); `settings`: stanje uvjeta, spaasove datoteke samo za čitanje i isključivanje.
	 */
	interface Props {
		container: string;
		mode: 'setup' | 'settings';
		view?: ExternalCaddyView | null;
		onclose?: () => void;
	}

	let { container, mode, view = null, onclose }: Props = $props();

	const GLOBAL_IMPORT = 'import spaas/global.caddy';

	let name = $state(untrack(() => container));
	/** ishod provjere i kontejner na koji se odnosi */
	let result = $state<{ container: string; check: ExternalCaddyCheck } | null>(null);
	let checking = $state(false);
	let busy = $state(false);
	let error = $state<unknown>(null);
	let copied = $state<string | null>(null);
	let confirmOff = $state(false);

	const target = $derived(name.trim());
	const ready = $derived(result !== null && result.container === target && result.check.ready);

	$effect(() => {
		untrack(() => {
			// provjera je POST: u načinu „prikaži kao“ poslužitelj je odbija
			if (target && !viewingAs(session.me)) check();
		});
	});

	async function check() {
		const c = target;
		checking = true;
		error = null;
		try {
			result = { container: c, check: await api.checkExternalCaddy(c) };
		} catch (e) {
			result = null;
			error = e;
		} finally {
			checking = false;
		}
	}

	async function start(action: () => Promise<{ jobId: string }>) {
		busy = true;
		error = null;
		try {
			await goto(`/jobs/${(await action()).jobId}`);
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}

	async function copy(text: string) {
		try {
			await navigator.clipboard.writeText(text);
			copied = text;
		} catch {
			copied = null; // bez dopuštenja preglednika tekst se i dalje može označiti
		}
	}
</script>

{#snippet snip(text: string)}
	<div class="snip">
		<pre dir="ltr">{text}</pre>
		<button type="button" class="link" onclick={() => copy(text)}
			>{copied === text ? t('rute.kopirano') : t('rute.kopiraj')}</button
		>
	</div>
{/snippet}

<div class="ext">
	<p class="mu small">{t('caddy.vlastitiOpis')}</p>
	{#if mode === 'setup'}
		<div class="field">
			<label for="ext-container">{t('caddy.vlastitiKontejner')}</label>
			<input id="ext-container" type="text" autocomplete="off" spellcheck="false" bind:value={name} />
		</div>
	{:else}
		<div class="note info" role="note">{t('caddy.vlastitiSkriveno')}</div>
		<p>{t('caddy.vlastitiKontejner')}: <code>{container}</code></p>
	{/if}

	{#if checking && !result}<p class="mu" role="status">{t('caddy.vlastitiProvjeravam')}</p>{/if}

	{#if result}
		<ul class="cond">
			{#each result.check.conditions as c (c.id)}
				<li>
					<Led state={c.ok ? 'ok' : 'err'} />
					<div>
						<span>{t(`caddy.uvjet.${c.id}`)}</span>
						{#if !c.ok && c.snippet}{@render snip(c.snippet)}{/if}
						{#if !c.ok && c.id === 'import-sites'}
							<p class="mu small">{t('caddy.vlastitiGlobal')}</p>
							{@render snip(GLOBAL_IMPORT)}
						{/if}
					</div>
				</li>
			{/each}
		</ul>
		{#if result.check.blockers.length > 0}
			<div class="note bad" role="alert">
				<b>{t('caddy.vlastitiZapreke')}</b>
				<ul>
					{#each result.check.blockers as b, i (i)}
						<li>{#if b.subject}<code>{b.subject}</code>{/if} {t(`greska.kod.${b.code}`)}</li>
					{/each}
				</ul>
			</div>
		{/if}
	{/if}

	{#if mode === 'setup'}<div class="note" role="note">{t('caddy.vlastitiUpozorenje')}</div>{/if}
	<SaveFeedback result={null} {error} />

	<div class="btns">
		{#if mode === 'setup'}
			<Btn
				variant="primary"
				disabled={!ready || busy || checking}
				onclick={() => start(() => api.enableExternalCaddy(target))}>{t('caddy.vlastitiUkljuci')}</Btn
			>
		{/if}
		<Btn disabled={checking || busy || !target} onclick={check}
			>{checking && result ? t('caddy.vlastitiProvjeravam') : t('caddy.vlastitiProvjeri')}</Btn
		>
		{#if mode === 'settings'}
			<Btn variant="danger" disabled={busy} onclick={() => (confirmOff = true)}>{t('caddy.vlastitiIskljuci')}</Btn>
		{/if}
		{#if onclose}<Btn onclick={onclose}>{t('potvrda.odustani')}</Btn>{/if}
	</div>

	{#if view}
		<Code title="spaas/sites.caddy" meta={t('preuzet.samoCitanje')} text={view.sites ?? ''} />
		<Code title="spaas/global.caddy" meta={t('preuzet.samoCitanje')} text={view.global ?? ''} />
	{/if}
</div>

<Confirm
	open={confirmOff}
	message={t('caddy.vlastitiPotvrda')}
	confirmLabel={t('caddy.vlastitiIskljuci')}
	onconfirm={() => {
		confirmOff = false;
		start(() => api.disableExternalCaddy());
	}}
	oncancel={() => (confirmOff = false)}
/>

<style>
	.ext {
		display: grid;
		gap: 12px;
	}

	.small {
		font-size: 12px;
	}

	.cond {
		list-style: none;
		border-top: 1px dashed var(--soft);
	}

	.cond li {
		display: grid;
		grid-template-columns: auto 1fr;
		gap: 10px;
		padding: 8px 0;
		border-bottom: 1px dashed var(--soft);
	}

	.snip {
		display: flex;
		gap: 10px;
		align-items: start;
		margin-top: 6px;
	}

	.snip pre {
		flex: 1;
		margin: 0;
		padding: 6px 10px;
		background: var(--scr);
		color: var(--scrtx);
		font-size: 12.5px;
		overflow-x: auto;
	}
</style>
