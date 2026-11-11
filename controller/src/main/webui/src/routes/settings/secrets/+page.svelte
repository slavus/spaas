<script lang="ts">
	import { api, describe, type SecretFile, type SecretsOverview } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import Chip from '#lib/ui/Chip.svelte';

	/**
	 * Tajne klastera (mockup `setSecrets`): stalni retci za ključeve koji nisu u gitu i po redak za svaku .age datoteku.
	 * Vrijednosti se nikad ne prikazuju, samo putanja, za koliko je primatelja šifrirano i gdje se koristi.
	 * Dodavanje recovery ključa i rotacija ključa klastera dolaze uz ponovno šifriranje (Task 14).
	 */
	let data = $state<SecretsOverview | null>(null);
	let error = $state<string | null>(null);

	/** ključevi izvan gita (ili samo javni u gitu); tekstovi su u `tajne.stalno.<ključ>.*` */
	const FIXED = ['kljucKlastera', 'wireguard', 'spaasControl', 'hostKljucevi'] as const;

	$effect(() => {
		load();
	});

	async function load() {
		try {
			data = await api.secrets();
		} catch (e) {
			error = describe(e);
		}
	}

	function stale(f: SecretFile): boolean {
		return f.stanzas !== f.expected || !f.decryptable;
	}

	function abbrev(recipient: string): string {
		return recipient.length > 16 ? `${recipient.slice(0, 8)}…${recipient.slice(-4)}` : recipient;
	}

	/** prijevod koda s rezervom za kod koji GUI još ne poznaje */
	function tr(prefix: string, code: string, fallback: string): string {
		const key = `${prefix}.${code}`;
		const text = t(key);
		return text === key ? t(`${prefix}.${fallback}`) : text;
	}

	const staleCount = $derived(data?.files.filter(stale).length ?? 0);
</script>

{#if error}
	<div class="note bad" role="alert">{error}</div>
{/if}

<table class="tight mb" data-testid="secrets-table">
	<thead>
		<tr>
			<th>{t('tajne.tajna')}</th>
			<th>{t('tajne.git')}</th>
			<th>{t('tajne.sifrirano')}</th>
			<th>{t('tajne.gdje')}</th>
			<th>{t('tajne.rotacija')}</th>
		</tr>
	</thead>
	<tbody>
		{#each FIXED as k (k)}
			<tr>
				<td><b>{t(`tajne.stalno.${k}.naziv`)}</b></td>
				<td class="mu sm">{t(`tajne.stalno.${k}.git`)}</td>
				<td class="mu">-</td>
				<td class="mu sm">{t(`tajne.stalno.${k}.gdje`)}</td>
				<td class="mu sm">{t(`tajne.stalno.${k}.rotacija`)}</td>
			</tr>
		{/each}
		{#if data}
			{#each data.files as f (f.path)}
				<tr class:drift={stale(f)} data-testid="secret-row">
					<td><b>{tr('tajne.vrsta', f.kind, 'other')}</b></td>
					<td class="mu sm path">{f.path}</td>
					<td class="enc">
						{t('tajne.primatelja', { n: f.stanzas, od: f.expected })}
						{#if f.stanzas !== f.expected}
							<Chip variant="drift">{t('tajne.ponovnoSifrirati')}</Chip>
						{/if}
						{#if !f.decryptable}
							<Chip variant="drift">{t('tajne.neDesifrira')}</Chip>
						{/if}
					</td>
					<td class="mu sm">{tr('tajne.koristi', f.usedWhere, 'unknown')}</td>
					<td class="mu sm">{tr('tajne.rotacijaVrsta', f.kind, 'other')}</td>
				</tr>
			{:else}
				<tr><td colspan="5" class="mu">{t('tajne.nema')}</td></tr>
			{/each}
		{/if}
	</tbody>
</table>

{#if staleCount > 0}
	<div class="note info stale" role="status">{t('tajne.zastarjelo', { n: staleCount })}</div>
{/if}

<div class="g2">
	<div>
		<h3 class="s">{t('tajne.primatelji')}</h3>
		{#if data}
			<table class="tight" data-testid="recipients">
				<tbody>
					{#each data.recipients as r (r.recipient)}
						<tr>
							<td>{r.kind === 'CLUSTER' ? t('tajne.klaster') : t('tajne.recovery', { oznaka: r.label })}</td>
							<td class="mu key" title={r.recipient}>{abbrev(r.recipient)}</td>
							<td class="mu">{r.kind === 'CLUSTER' ? t('tajne.kontroler') : t('tajne.recoveryOpis')}</td>
						</tr>
					{:else}
						<tr><td class="mu">{t('tajne.nemaPrimatelja')}</td></tr>
					{/each}
				</tbody>
			</table>
		{/if}
	</div>
	<div class="note info"><b>{t('tajne.oporavakNaslov')}</b> {t('tajne.oporavak')}</div>
</div>

<style>
	.mb {
		margin-bottom: 18px;
	}

	.sm {
		font-size: 12px;
	}

	.path,
	.key {
		word-break: break-all;
	}

	.enc {
		font-size: 12.5px;
	}

	.enc :global(.chip) {
		margin-left: 6px;
	}

	tr.drift td {
		background: color-mix(in srgb, var(--hi) 14%, transparent);
	}

	tr.drift td:first-child {
		box-shadow: inset 3px 0 var(--hi);
	}

	.stale {
		margin-bottom: 18px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 12px;
	}
</style>
