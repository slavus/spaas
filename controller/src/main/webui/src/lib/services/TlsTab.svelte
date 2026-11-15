<script lang="ts">
	import { goto } from '$app/navigation';
	import { can, viewingAs } from '../access';
	import { api, describe, type TlsCert } from '../api';
	import { when } from '../format';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';

	/**
	 * Kartica TLS: certifikati koje servis traži labelama `spaas.tls.*` i stanje isporuke (izdavatelj, istek, node,
	 * zadnja isporuka, greška). „Isporuči sada“ uz `svc.deploy` pokreće posao; u načinu „prikaži kao“ onemogućen.
	 */
	interface Props {
		service: string;
	}

	let { service }: Props = $props();

	let certs = $state<TlsCert[] | null>(null);
	let loadError = $state<unknown>(null);
	let busy = $state(false);
	let error = $state<unknown>(null);

	const deploy = $derived(can(session.me, 'svc.deploy', service));

	$effect(() => {
		void load(service);
	});

	async function load(n: string) {
		try {
			certs = (await api.serviceTls(n)).certs;
			loadError = null;
		} catch (e) {
			loadError = e;
		}
	}

	async function deliver() {
		busy = true;
		error = null;
		try {
			const r = await api.deliverTls(service);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = e;
		} finally {
			busy = false;
		}
	}
</script>

<div>
	{#if loadError}
		<div class="note bad" role="alert">{describe(loadError)}</div>
	{:else if certs === null}
		<p class="mu">{t('tls.ucitavam')}</p>
	{:else if certs.length === 0}
		<p class="empty">{t('tls.prazno')}</p>
	{:else}
		<table class="tight">
			<thead>
				<tr>
					<th>{t('tls.imena')}</th>
					<th>{t('tls.kontejner')}</th>
					<th>{t('tls.format')}</th>
					<th>{t('tls.izdavatelj')}</th>
					<th>{t('tls.istek')}</th>
					<th>{t('tls.node')}</th>
					<th>{t('tls.isporuka')}</th>
				</tr>
			</thead>
			<tbody>
				{#each certs as c (c.container + '|' + c.names[0])}
					<tr>
						<td><b>{c.names.join(', ')}</b></td>
						<td class="mu">{c.container}</td>
						<td class="mu">{c.format}</td>
						<td class="mu">{c.issuer ?? '—'}</td>
						<td>{c.notAfter ? when(c.notAfter) : '—'}</td>
						<td class="mu">{c.node ?? '—'}</td>
						<td>{c.deliveredAt ? when(c.deliveredAt) : t('tls.nijeIsporuceno')}</td>
					</tr>
					{#if c.error || c.reloadError}
						<tr>
							<td colspan="7">
								{#if c.error}<div class="note bad" role="alert">{c.error}</div>{/if}
								{#if c.reloadError}<div class="note bad" role="alert">{c.reloadError}</div>{/if}
							</td>
						</tr>
					{/if}
				{/each}
			</tbody>
		</table>
	{/if}

	{#if deploy && certs && certs.length > 0}
		<div class="btns">
			<Btn variant="dark" disabled={busy || viewingAs(session.me)} onclick={deliver}>{t('tls.isporuciSada')}</Btn>
		</div>
		{#if error}<div class="note bad" role="alert">{describe(error)}</div>{/if}
	{/if}
	<div class="note info">{t('tls.napomena')}</div>
</div>
