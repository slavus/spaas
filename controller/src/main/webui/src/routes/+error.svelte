<script lang="ts">
	import { page } from '$app/state';
	import { pick } from '#lib/errorInfo.ts';
	import { t } from '#lib/i18n/t.ts';
	import Btn from '#lib/ui/Btn.svelte';

	const err = $derived(page.error);
	const kind = $derived(err?.kind ?? (page.status === 404 ? 'nema' : 'kod'));
	const quips: string[] = [];
	for (let i = 1; i <= 12; i++) {
		const v = t(`stranicaGreske.dosjetke.d${i}`);
		if (!v.startsWith('stranicaGreske.')) quips.push(v);
	}
	// dosjetka se bira jednom po prikazu, ne pri svakom re-renderu
	const quip = pick(quips.length ? quips : ['…']);
	const when = new Date().toISOString();

	const details = $derived(
		[
			`status: ${page.status}`,
			`stranica: ${page.url.pathname}`,
			`vrijeme: ${when}`,
			err?.apiStatus ? `odgovor kontrolera: HTTP ${err.apiStatus}` : null,
			err?.errorId ? `oznaka u logu: ${err.errorId}` : null,
			err?.detail ? `detalj: ${err.detail}` : null
		]
			.filter(Boolean)
			.join('\n')
	);

	let copied = $state(false);
	async function copy() {
		try {
			await navigator.clipboard.writeText(details);
			copied = true;
		} catch {
			copied = false;
		}
	}
</script>

<svelte:head><title>{page.status} · spaas</title></svelte:head>

<section class="err" data-testid="error-page">
	<div class="code">{page.status}</div>
	<div class="body">
		<h1>{t(`stranicaGreske.uzrok.${kind}.naslov`)}</h1>
		<p class="quip">„{quip}“</p>

		<h2>{t('stranicaGreske.zasto')}</h2>
		<p>{t(`stranicaGreske.uzrok.${kind}.opis`)}</p>
		{#if kind !== 'nema' && err?.message && err.message !== t(`stranicaGreske.uzrok.${kind}.naslov`)}
			<p class="msg">{err.message}</p>
		{/if}

		<h2>{t('stranicaGreske.stoSad')}</h2>
		<p>{t(`stranicaGreske.uzrok.${kind}.savjet`)}</p>

		<pre class="det">{details}</pre>

		<div class="btns">
			<Btn variant="primary" onclick={() => location.reload()}>{t('greska.ponovi')}</Btn>
			<Btn href="/">{t('stranicaGreske.naPregled')}</Btn>
			<Btn onclick={copy}>{copied ? t('stranicaGreske.kopirano') : t('stranicaGreske.kopiraj')}</Btn>
		</div>
	</div>
</section>

<style>
	.err {
		display: grid;
		grid-template-columns: auto 1fr;
		gap: 32px;
		max-width: 980px;
		margin: 48px auto;
		padding: 32px;
		background: var(--white);
		border: 2px solid var(--ink);
		box-shadow: 6px 6px 0 var(--soft);
	}
	.code {
		font: 700 120px/0.9 var(--cond);
		color: var(--or);
		letter-spacing: -2px;
	}
	h1 {
		font: 700 34px/1.1 var(--cond);
		margin-bottom: 8px;
	}
	h2 {
		font-size: 13px;
		text-transform: uppercase;
		letter-spacing: 1px;
		color: var(--mu);
		margin: 20px 0 6px;
	}
	.quip {
		color: var(--or2);
		font-style: italic;
	}
	.msg {
		margin-top: 8px;
		padding: 8px 10px;
		border-inline-start: 3px solid var(--err);
		background: var(--panel2);
		word-break: break-word;
	}
	.det {
		margin-top: 18px;
		padding: 12px 14px;
		background: var(--scr);
		color: var(--scrtx);
		font-size: 12px;
		white-space: pre-wrap;
		word-break: break-word;
	}
	.btns {
		display: flex;
		gap: 10px;
		margin-top: 18px;
		flex-wrap: wrap;
	}
	@media (max-width: 700px) {
		.err {
			grid-template-columns: 1fr;
			margin: 16px;
			padding: 20px;
		}
		.code {
			font-size: 80px;
		}
	}
</style>
