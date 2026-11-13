<script lang="ts">
	import { onDestroy, untrack, type Snippet } from 'svelte';
	import { can, viewingAs } from '../access';
	import { api, describe, type EnvEntry, type EnvKeyChange } from '../api';
	import { when } from '../format';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Code from '../ui/Code.svelte';
	import Deny from '../ui/Deny.svelte';
	import {
		applyImport,
		duplicateKeys,
		generateSecret,
		importPreview,
		isSecretKey,
		rowsToText,
		textToRows,
		type EnvRow,
		type ImportPreview,
		type Invalid
	} from './env';

	/**
	 * Kartica .env: tablica ili tekst, ručna oznaka tajne, generiranje, uvoz zalijepljenog .env-a i stupac
	 * „Promijenjeno“ (samo vrijeme i autor iz povijesti gita). Vrijednosti tajni preglednik ne dobiva, osim na
	 * izričit „prikaži“ uz `svc.secrets` (30 s, samo u memoriji kartice). Bez `svc.secrets` tajna se može zamijeniti
	 * („nova vrijednost“, prazno zadržava staru), ali se postojeća vrijednost nikad ne čita.
	 */
	interface Props {
		service: string;
		node: string;
		/** HEAD iz kojeg je .env učitan; promjena ponovno čita povijest ključeva */
		head: string;
		/** .env kakav je u gitu (za oznaku „nespremljeno“) */
		loaded: EnvEntry[];
		rows: EnvRow[];
		footer: string | null;
		message: string;
		busy: boolean;
		onsave: () => void;
		feedback?: Snippet;
	}

	let {
		service,
		node,
		head,
		loaded,
		rows = $bindable(),
		footer = $bindable(),
		message = $bindable(),
		busy,
		onsave,
		feedback
	}: Props = $props();

	/** izmjena .env-a traži `svc.env` na servisu */
	const allowed = $derived(can(session.me, 'svc.env', service));
	const locked = $derived(!allowed || viewingAs(session.me));
	/** čitanje tajni („prikaži“) traži `svc.secrets`; nikad u načinu „prikaži kao“ */
	const canReveal = $derived(can(session.me, 'svc.secrets', service) && !viewingAs(session.me));
	/** bez `svc.secrets`: tekstni način skrivenu tajnu piše kao `KLJUČ=` s oznakom iznad */
	const hiddenMark = $derived(can(session.me, 'svc.secrets', service) ? null : t('servis.envTajnaSkrivenaOznaka'));

	/** koliko dugo je prikazana vrijednost tajne vidljiva */
	const REVEAL_MS = 30_000;
	/** prikazane vrijednosti po ključu; brišu se nakon {@link REVEAL_MS}, pri promjeni servisa i izlasku s kartice */
	let revealed = $state<Record<string, string>>({});
	let revealError = $state<unknown>(null);
	const timers = new Map<string, ReturnType<typeof setTimeout>>();

	function hide(key: string) {
		clearTimeout(timers.get(key));
		timers.delete(key);
		delete revealed[key];
	}

	function hideAll() {
		for (const k of [...timers.keys()]) hide(k);
		revealed = {};
	}

	async function reveal(key: string) {
		revealError = null;
		// odgovor za servis s kojeg je korisnik u međuvremenu otišao ne prikazuje se (isti ključ drugog servisa)
		const svc = service;
		try {
			const { value } = await api.revealEnv(svc, key);
			if (svc !== service) return;
			hide(key);
			revealed[key] = value;
			timers.set(
				key,
				setTimeout(() => hide(key), REVEAL_MS)
			);
		} catch (e) {
			if (svc === service) revealError = e;
		}
	}

	$effect(() => {
		void service;
		untrack(hideAll);
	});
	onDestroy(hideAll);

	let mode = $state<'table' | 'text'>('table');
	let text = $state('');
	let textInvalid = $state<Invalid[]>([]);
	let textDuplicates = $state<string[]>([]);
	/** greške teksta prikazuju se tek kad se tekst pokuša primijeniti (prelazak u tablicu, spremanje) */
	let showTextErrors = $state(false);
	let history = $state<Record<string, EnvKeyChange>>({});
	/** povijest se nije mogla pročitati (npr. .env.age se ne dešifrira); null kad je u redu */
	let historyError = $state<string | null>(null);
	let generated = $state<string | null>(null);

	let importing = $state(false);
	let importText = $state('');
	let preview = $state<ImportPreview | null>(null);

	$effect(() => {
		const n = service;
		void head;
		api.envHistory(n).then(
			(h) => {
				history = h;
				historyError = null;
			},
			(e: unknown) => {
				// povijest nije poznata: ne smije izgledati kao „starije“
				history = {};
				historyError = e instanceof Error && e.message ? e.message : t('servis.envPovijestNepoznata');
			}
		);
	});

	const duplicates = $derived(mode === 'text' ? (showTextErrors ? textDuplicates : []) : duplicateKeys(rows));
	const textErrors = $derived(
		mode === 'text' && showTextErrors && (textInvalid.length > 0 || textDuplicates.length > 0)
	);

	function invalidText(i: Invalid): string {
		const what =
			i.kind === 'quote'
				? t('servis.envGreskaNavodnik', { kljuc: i.key ?? '' })
				: i.kind === 'mask'
					? t('servis.envGreskaMaska', { kljuc: i.key ?? '' })
					: t('servis.envGreskaFormat');
		return `${t('servis.envGreskaRed', { n: i.line })}: ${what}`;
	}

	function changedLabel(r: EnvRow): string {
		const before = loaded.find((e) => e.key === r.key);
		if (!r.existing || !before) return t('servis.envNovo');
		const valueChanged = r.hidden ? r.value !== '' || r.cleared === true : r.value !== (before.value ?? '');
		if (valueChanged || r.secret !== before.secret || r.comment !== (before.comment ?? null))
			return t('servis.envNespremljeno');
		const h = history[r.key];
		if (h) return t('servis.envPromjenaKada', { kada: when(h.time), autor: h.author });
		return historyError ? t('servis.envPovijestNepoznata') : t('servis.envStarije');
	}

	function add(secret: boolean) {
		rows.push({ key: '', value: '', secret, existing: false, hidden: false, comment: null, touched: secret });
	}

	function setKey(r: EnvRow, key: string) {
		r.key = key;
		if (!r.touched) r.secret = isSecretKey(key.trim());
	}

	function setSecret(r: EnvRow, secret: boolean) {
		r.secret = secret;
		r.touched = true;
	}

	function generate(r: EnvRow) {
		r.value = generateSecret();
		generated = t('servis.envGenerirano', { kljuc: r.key || '…' });
	}

	/** retci u trenutku prelaska u tekst: od njih se zna koja je tajna skrivena i koji ključ postoji u gitu */
	let textBase: EnvRow[] = [];

	/** Tekst natrag u retke (i dok se tipka, da prelazak na drugu karticu ne izgubi ispravan tekst). */
	function applyText(): boolean {
		const r = textToRows(text, textBase, hiddenMark);
		textInvalid = r.invalid;
		textDuplicates = r.duplicates;
		if (r.invalid.length || r.duplicates.length) return false;
		rows = r.rows;
		footer = r.footer;
		return true;
	}

	function toText() {
		if (mode === 'text') return;
		textBase = $state.snapshot(rows) as EnvRow[];
		text = rowsToText(rows, footer, hiddenMark);
		textInvalid = [];
		textDuplicates = [];
		showTextErrors = false;
		importing = false;
		mode = 'text';
	}

	// nakon spremanja (nov .env iz gita) tekst se piše iznova iz spremljenih redaka
	let shownLoaded: EnvEntry[] | null = null;
	$effect(() => {
		const first = shownLoaded === null;
		if (loaded === shownLoaded) return;
		shownLoaded = loaded;
		if (first) return;
		untrack(() => {
			if (mode === 'text') {
				mode = 'table';
				toText();
			}
		});
	});

	function toTable() {
		if (mode === 'table') return;
		showTextErrors = true;
		if (applyText()) mode = 'table';
	}

	function save() {
		if (mode === 'text') {
			showTextErrors = true;
			if (!applyText()) return;
		}
		onsave();
	}

	function showPreview() {
		preview = importPreview(rows, importText);
	}

	function confirmImport() {
		if (!preview) return;
		rows = applyImport(rows, preview);
		closeImport();
	}

	function closeImport() {
		importing = false;
		importText = '';
		preview = null;
	}
</script>

<div class="gm">
	<div>
		<div class="fbar">
			<p class="mu desc">{t('servis.envOpis')}</p>
			<div class="modes" role="group" aria-label={t('servis.envNacin')}>
				<button type="button" class="u" class:on={mode === 'table'} aria-pressed={mode === 'table'} onclick={toTable}
					>{t('servis.envTablica')}</button
				>
				<button type="button" class="u" class:on={mode === 'text'} aria-pressed={mode === 'text'} onclick={toText}
					>{t('servis.envTekst')}</button
				>
			</div>
		</div>

		<!-- bez svc.env (i u načinu „prikaži kao“) sve je samo za čitanje; kontroler izmjenu i odbija -->
		<fieldset class="bare" disabled={locked}>
			{#if mode === 'text'}
				<p class="mu desc">{hiddenMark ? t('servis.envTekstOpisBezCitanja') : t('servis.envTekstOpis')}</p>
				<Code title="services/{service}/.env">
					<textarea class="ed" dir="ltr" spellcheck="false" aria-label=".env" value={text}
						oninput={(e) => {
							text = e.currentTarget.value;
							applyText();
						}}></textarea>
				</Code>
				{#if showTextErrors && textInvalid.length}
					<div class="note bad" role="alert">
						<b>{t('servis.envTekstGreske')}</b>
						<ul>
							{#each textInvalid as i (i.line)}<li>{invalidText(i)}</li>{/each}
						</ul>
					</div>
				{/if}
			{:else}
				{#if rows.length === 0}
					<p class="empty">{t('servis.envPrazno')}</p>
				{:else}
					<table class="tight env">
						<thead>
							<tr>
								<th>{t('servis.envKljuc')}</th>
								<th>{t('servis.envVrijednost')}</th>
								<th></th>
								<th>{t('servis.envPromijenjeno')}</th>
								<th></th>
							</tr>
						</thead>
						<tbody>
							{#each rows as row, i (i)}
								<tr>
									<td>
										{#if row.existing}
											<code>{row.key}</code>
										{:else}
											<input
												type="text"
												aria-label={t('servis.envKljuc')}
												value={row.key}
												oninput={(e) => setKey(row, e.currentTarget.value)}
											/>
										{/if}
									</td>
									<td>
										{#if row.secret || row.hidden}
											<input
												type="password"
												autocomplete="new-password"
												placeholder={row.hidden
													? canReveal
														? t('servis.tajnaSkrivena')
														: t('servis.envNovaVrijednost')
													: ''}
												aria-label={row.key || t('servis.envVrijednost')}
												bind:value={row.value}
											/>
										{:else}
											<input type="text" aria-label={row.key || t('servis.envVrijednost')} bind:value={row.value} />
										{/if}
										{#if allowed && row.hidden && row.existing && revealed[row.key] !== undefined}
											<p class="revealed">
												<code data-testid="revealed-{row.key}">{revealed[row.key]}</code>
												<span class="mu">{t('servis.envPrikazano30')}</span>
											</p>
										{/if}
										{#if row.hidden && !row.secret && row.value === ''}
											<p class="hint">{t('servis.envTajnaTrebaVrijednost')}</p>
										{/if}
										{#if row.cleared && row.value === ''}
											<p class="hint">{t('servis.envIspraznjena')}</p>
										{/if}
									</td>
									<td class="flag">
										<label class="check">
											<input
												type="checkbox"
												checked={row.secret}
												onchange={(e) => setSecret(row, e.currentTarget.checked)}
											/>
											{t('servis.envTajna')}
										</label>
									</td>
									<td class="mu when">{changedLabel(row)}</td>
									<td class="acts">
										{#if row.hidden && row.existing && canReveal && allowed}
											{#if revealed[row.key] !== undefined}
												<button type="button" class="u act" onclick={() => hide(row.key)}>{t('servis.envSakrij')}</button>
											{:else}
												<button
													type="button"
													class="u act"
													aria-label={t('servis.envPrikaziZa', { kljuc: row.key })}
													onclick={() => reveal(row.key)}>{t('servis.envPrikazi')}</button
												>
											{/if}
										{/if}
										{#if row.secret}
											<button type="button" class="u act" onclick={() => generate(row)}>{t('servis.envGeneriraj')}</button>
										{/if}
										{#if row.hidden && row.cleared}
											<button type="button" class="u act" onclick={() => (row.cleared = false)}
												>{t('servis.envVratiStaru')}</button
											>
										{:else if row.hidden}
											<button
												type="button"
												class="u act"
												onclick={() => {
													row.value = '';
													row.cleared = true;
												}}>{t('servis.envIsprazni')}</button
											>
										{/if}
										<button type="button" class="u act" onclick={() => rows.splice(i, 1)}>{t('servis.envUkloni')}</button>
									</td>
								</tr>
							{/each}
						</tbody>
					</table>
				{/if}
				<div class="btns add">
					<button type="button" class="u act" onclick={() => add(false)}>{t('servis.envDodaj')}</button>
					<button type="button" class="u act" onclick={() => add(true)}>{t('servis.envDodajTajnu')}</button>
					{#if !importing}
						<button type="button" class="u act" onclick={() => (importing = true)}>{t('servis.envUvoz')}</button>
					{/if}
				</div>
				{#if generated}<p class="mu desc" role="status">{generated}</p>{/if}

				{#if importing}
					<div class="import">
						<p class="mu desc">{t('servis.envUvozOpis')}</p>
						<label class="lbl" for="env-import">{t('servis.envUvozTekst')}</label>
						<textarea
							id="env-import"
							class="paste"
							spellcheck="false"
							bind:value={importText}
							oninput={() => (preview = null)}
						></textarea>
						<div class="btns">
							<Btn disabled={!importText.trim()} onclick={showPreview}>{t('servis.envUvozPregled')}</Btn>
							<Btn onclick={closeImport}>{t('servis.envUvozOdustani')}</Btn>
						</div>
						{#if preview}
							<section class="preview" aria-label={t('servis.envUvozPregled')}>
								{#each [['envUvozNovi', preview.added], ['envUvozPromijenjeni', preview.changed], ['envUvozIsti', preview.same], ['envUvozDupli', preview.duplicates]] as [label, keys] (label)}
									{#if keys.length}
										<div>
											<b>{t(`servis.${label}`)}</b>
											<ul>{#each keys as k (k)}<li><code>{k}</code></li>{/each}</ul>
										</div>
									{/if}
								{/each}
								{#if preview.invalid.length}
									<div>
										<b>{t('servis.envUvozNeispravni')}</b>
										<ul>{#each preview.invalid as i (i.line)}<li>{invalidText(i)}</li>{/each}</ul>
									</div>
								{/if}
								{#if preview.added.length + preview.changed.length === 0}
									<p class="mu">{t('servis.envUvozNista')}</p>
								{:else}
									<Btn variant="dark" onclick={confirmImport}>{t('servis.envUvozPrimijeni')}</Btn>
								{/if}
							</section>
						{/if}
					</div>
				{/if}
			{/if}
		</fieldset>
		{#if canReveal && !allowed && mode === 'table'}
			<!-- svc.secrets bez svc.env: obrazac je zaključan, ali tajne se mogu prikazati -->
			<section class="reveal-list" aria-label={t('servis.envTajneCitanje')}>
				<h3 class="s">{t('servis.envTajneCitanje')}</h3>
				{#each rows.filter((r) => r.hidden && r.existing) as row (row.key)}
					<div class="rl">
						<code>{row.key}</code>
						{#if revealed[row.key] !== undefined}
							<code data-testid="revealed-{row.key}">{revealed[row.key]}</code>
							<button type="button" class="u act" onclick={() => hide(row.key)}>{t('servis.envSakrij')}</button>
						{:else}
							<button
								type="button"
								class="u act"
								aria-label={t('servis.envPrikaziZa', { kljuc: row.key })}
								onclick={() => reveal(row.key)}>{t('servis.envPrikazi')}</button
							>
						{/if}
					</div>
				{/each}
			</section>
		{/if}
		{#if revealError}<div class="note bad" role="alert">{describe(revealError)}</div>{/if}
		{#if duplicates.length}
			<div class="note bad" role="alert">{t('servis.envDupli', { kljucevi: duplicates.join(', ') })}</div>
		{/if}
	</div>
	<div class="side">
		{#if allowed}
			<label class="lbl" for="emsg">{t('servis.porukaCommita')}</label>
			<input id="emsg" type="text" disabled={locked} bind:value={message} />
			<div class="btns">
				<Btn
					variant="primary"
					disabled={locked || busy || !message.trim() || (mode === 'table' && duplicates.length > 0)}
					onclick={save}>{busy ? t('servis.spremam') : t('servis.spremi')}</Btn
				>
			</div>
			{#if textErrors}<p class="mu desc">{t('servis.envTekstGreske')}</p>{/if}
			{@render feedback?.()}
		{:else}
			<Deny perm="svc.env" />
		{/if}
		<Code title={t('servis.envGdje')}>
			<pre><span class="c">{t('servis.envGdjeGit')}</span>
services/{service}/.env.age
<span class="c">{t('servis.envGdjeNode', { node })}</span>
/services/{service}/.env</pre>
		</Code>
		<div class="note info">{t('servis.envPovijestOpis')}</div>
		{#if historyError}<div class="note bad" role="alert">{historyError}</div>{/if}
	</div>
</div>

<style>
	fieldset.bare {
		border: 0;
		margin: 0;
		padding: 0;
		min-width: 0;
	}

	.fbar {
		display: flex;
		flex-wrap: wrap;
		justify-content: space-between;
		align-items: baseline;
		gap: 10px;
	}

	.modes {
		display: flex;
		gap: 12px;
	}

	.modes button,
	.act {
		background: none;
		border: 0;
		padding: 0;
		font-size: 12.5px;
		color: var(--mu);
	}

	.modes button.on {
		color: var(--ink);
		font-weight: 700;
		text-decoration: none;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	.side {
		display: grid;
		gap: 14px;
		align-content: start;
	}

	.lbl {
		font-weight: 700;
		margin-bottom: -6px;
	}

	textarea.ed {
		display: block;
		width: 100%;
		border: 0;
		min-height: 420px;
	}

	textarea.paste {
		width: 100%;
		min-height: 140px;
		font-family: var(--mono);
	}

	.env td {
		vertical-align: middle;
	}

	.env td:first-child {
		white-space: nowrap;
		width: 30%;
	}

	.flag {
		width: 80px;
		font-size: 12px;
	}

	.when {
		width: 150px;
		font-size: 12px;
	}

	.acts {
		width: 130px;
		text-align: end;
		white-space: nowrap;
	}

	.acts .act + .act {
		margin-inline-start: 10px;
	}

	.reveal-list {
		margin-top: 16px;
		display: grid;
		gap: 6px;
		font-size: 12.5px;
	}

	.rl {
		display: flex;
		gap: 10px;
		align-items: baseline;
		word-break: break-all;
	}

	.revealed {
		margin-top: 4px;
		font-size: 12px;
		display: flex;
		gap: 8px;
		align-items: baseline;
		word-break: break-all;
	}

	.hint {
		font-size: 12px;
		color: var(--bad, #b00);
		margin-top: 4px;
	}

	.add {
		margin-top: 14px;
		display: flex;
		gap: 16px;
	}

	.import {
		margin-top: 16px;
		padding-top: 12px;
		border-top: 1px dashed var(--soft);
		display: grid;
		gap: 10px;
	}

	.preview {
		display: grid;
		gap: 10px;
		font-size: 13px;
	}

	.preview ul {
		margin-block: 4px 0;
		margin-inline: 18px 0;
	}

	.side pre .c {
		color: var(--mu);
	}

	@media (max-width: 720px) {
		.env td:first-child,
		.when,
		.acts {
			white-space: normal;
			width: auto;
		}
	}
</style>
