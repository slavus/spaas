<script lang="ts">
	import { describe } from '../api';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Chip from '../ui/Chip.svelte';

	/**
	 * Vjerodajnice samo za upis: kontroler vraća samo imena ključeva, vrijednosti se upisuju u polja za lozinku i nakon
	 * spremanja se brišu iz forme. Spremanje zamjenjuje sve ključeve, pa se traži vrijednost za svaki redak.
	 */
	interface Props {
		label: string;
		/** spremljeni ključevi (samo imena) */
		keys: string[];
		/** ključevi koje cilj očekuje (npr. AWS_ACCESS_KEY_ID za S3) */
		suggested: string[];
		/** spremljeni ključevi i, ako ga je kontroler pokrenuo, posao instalacije na nodeu */
		onsave: (env: Record<string, string>) => Promise<{ keys: string[]; jobId?: string }>;
	}

	let { label, keys, suggested, onsave }: Props = $props();

	interface Row {
		key: string;
		value: string;
		/** ime upisuje korisnik */
		custom: boolean;
	}

	// svelte-ignore state_referenced_locally
	let saved = $state<string[]>([...keys]);
	// svelte-ignore state_referenced_locally
	let rows = $state<Row[]>(blankRows(keys));
	let busy = $state(false);
	let error = $state<string | null>(null);
	let done = $state(false);
	let jobId = $state<string | null>(null);

	function blankRows(names: string[]): Row[] {
		const all = [...names, ...suggested.filter((s) => !names.includes(s))];
		return all.map((key) => ({ key, value: '', custom: false }));
	}

	async function save() {
		error = null;
		done = false;
		const filled = rows.filter((r) => r.key.trim() !== '');
		const missing = filled.find((r) => r.value === '');
		if (filled.length === 0) {
			error = t('postavke.vjerodajnicePrazno');
			return;
		}
		if (missing) {
			error = t('postavke.vjerodajniceBezVrijednosti', { kljuc: missing.key.trim() });
			return;
		}
		const env = Object.fromEntries(filled.map((r) => [r.key.trim(), r.value]));
		busy = true;
		try {
			const r = await onsave(env);
			saved = r.keys;
			jobId = r.jobId ?? null;
			done = true;
			rows = blankRows(saved);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}
</script>

<div class="creds" role="group" aria-label={label}>
	<div class="keys">
		<span class="mu">{t('postavke.spremljeniKljucevi')}</span>
		{#each saved as k (k)}<Chip variant="ghost">{k}</Chip>{:else}<span class="mu">{t('postavke.nema')}</span>{/each}
	</div>
	<div class="rows">
		{#each rows as row, i (i)}
			<div class="row">
				{#if row.custom}
					<input type="text" class="key" spellcheck="false" placeholder={t('postavke.imeKljucaPrimjer')} aria-label={t('postavke.imeKljuca')} bind:value={row.key} />
				{:else}
					<code class="key">{row.key}</code>
				{/if}
				<input
					type="password"
					autocomplete="new-password"
					spellcheck="false"
					placeholder={saved.includes(row.key) ? t('postavke.novaVrijednost') : t('postavke.vrijednost')}
					aria-label={row.key || t('postavke.vrijednost')}
					bind:value={row.value}
				/>
				<button type="button" class="rm" aria-label={t('servis.envUkloni')} onclick={() => rows.splice(i, 1)}>×</button>
			</div>
		{/each}
	</div>
	<div class="btns">
		<Btn disabled={busy} onclick={save}>{busy ? t('servis.spremam') : t('postavke.spremiVjerodajnice')}</Btn>
		<button type="button" class="u add" onclick={() => rows.push({ key: '', value: '', custom: true })}
			>{t('postavke.dodajKljuc')}</button
		>
		{#if done}<span class="ok-t small" role="status"
				>{t('postavke.vjerodajniceSpremljene')}{#if jobId}
					· <a class="u" href="/jobs/{jobId}">{t('posao.otvori')}</a>{/if}</span
			>{/if}
	</div>
	{#if error}<div class="note bad" role="alert">{error}</div>{/if}
</div>

<style>
	.creds {
		display: grid;
		gap: 10px;
	}

	.keys {
		display: flex;
		flex-wrap: wrap;
		gap: 6px;
		align-items: center;
		font-size: 12.5px;
	}

	.rows {
		display: grid;
		gap: 6px;
	}

	.row {
		display: grid;
		grid-template-columns: minmax(0, 220px) minmax(0, 1fr) 24px;
		gap: 8px;
		align-items: center;
	}

	code.key {
		font-size: 12px;
		padding: 4px 6px;
		overflow: hidden;
		text-overflow: ellipsis;
		white-space: nowrap;
	}

	input.key {
		font-size: 12px;
	}

	.rm {
		background: none;
		border: 0;
		color: var(--mu);
		font-size: 18px;
		cursor: pointer;
	}

	.rm:hover {
		color: var(--err);
	}

	.add {
		background: none;
		border: 0;
		font-size: 12.5px;
	}

	.small {
		font-size: 12px;
	}
</style>
