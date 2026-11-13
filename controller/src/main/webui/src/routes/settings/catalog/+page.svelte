<script lang="ts">
	import { onDestroy } from 'svelte';
	import { api, describe, type CatalogDiff, type CatalogEntry, type CatalogSourceView } from '#lib/api.ts';
	import { entryState, isAbort, sourceProblem, vendorBlocked, waitForJob } from '#lib/catalog.ts';
	import { short, when } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';
	import Panel from '#lib/ui/Panel.svelte';
	import { portal } from '#lib/ui/portal.ts';

	/**
	 * Katalozi predložaka s interneta. Predložak iz kataloga čarobnjak ne vidi dok se ne vendora u repo klastera
	 * (templates/<id>/); vendoranje i nadogradnja su commit uz potvrdu (HEAD iz diffa).
	 */
	let sources = $state<CatalogSourceView[] | null>(null);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let busy = $state(false);

	// obrazac izvora (dodavanje ili izmjena po imenu)
	let editing = $state<string | null>(null);
	let name = $state('');
	let url = $state('');
	let ref = $state('');
	const problem = $derived(name || url || ref ? sourceProblem(name, url, ref) : null);
	let removing = $state<string | null>(null);
	/** pomaknuti tag: izvor i novi commit koji admin izričito prihvaća */
	let repinning = $state<{ name: string; commit: string } | null>(null);

	// dijalog vendoranja
	let target = $state<{ catalog: string; entry: CatalogEntry } | null>(null);
	let diff = $state<CatalogDiff | null>(null);
	let allowDraft = $state(false);
	let replaceCatalog = $state(false);
	let dialogError = $state<string | null>(null);
	let dialogBusy = $state(false);
	const blocked = $derived(target ? vendorBlocked(target.entry, allowDraft) : null);
	const needsReplace = $derived(!!diff?.replacesCatalog && !replaceCatalog);

	$effect(() => {
		load();
	});

	/** napuštena stranica prekida čekanje poslova osvježavanja (bez daljnjih upita) */
	const leaving = new AbortController();
	onDestroy(() => leaving.abort());

	async function load() {
		try {
			sources = await api.catalogs();
		} catch (e) {
			error = describe(e);
		}
	}

	async function run(call: () => Promise<unknown>, done?: string) {
		busy = true;
		error = null;
		message = null;
		try {
			await call();
			if (done) {
				message = done;
				toast(done);
			}
			await load();
		} catch (e) {
			if (!isAbort(e)) error = describe(e);
		} finally {
			busy = false;
		}
	}

	function edit(s: CatalogSourceView) {
		editing = s.name;
		name = s.name;
		url = s.url;
		ref = s.ref;
	}

	function resetForm() {
		editing = null;
		name = '';
		url = '';
		ref = '';
	}

	async function saveSource() {
		const n = name.trim();
		await run(() => api.putCatalogSource(n, url.trim(), ref.trim()), t('katalog.izvorSpremljen', { ime: n }));
		if (!error) resetForm();
	}

	async function removeSource() {
		const n = removing;
		removing = null;
		if (n) await run(() => api.removeCatalogSource(n), t('katalog.izvorUklonjen', { ime: n }));
	}

	/** osvježavanje je posao na kontroleru: čeka se kraj, a greške su uz izvore u popisu */
	async function refreshAll() {
		await run(async () => {
			await waitForJob((await api.refreshCatalogs()).jobId, 1000, leaving.signal);
		});
	}

	async function refreshOne(n: string) {
		await run(async () => {
			await waitForJob((await api.refreshCatalog(n)).jobId, 1000, leaving.signal);
		});
	}

	async function repin() {
		const r = repinning;
		repinning = null;
		if (!r) return;
		await run(async () => {
			await api.pinCatalog(r.name, r.commit);
			await waitForJob((await api.refreshCatalog(r.name)).jobId, 1000, leaving.signal);
		}, t('katalog.pinPrihvacen', { ime: r.name, commit: short(r.commit) }));
	}

	async function openVendor(catalog: string, entry: CatalogEntry) {
		target = { catalog, entry };
		diff = null;
		allowDraft = false;
		replaceCatalog = false;
		dialogError = null;
		try {
			diff = await api.catalogDiff(catalog, entry.id);
		} catch (e) {
			dialogError = describe(e);
		}
	}

	function close() {
		target = null;
		diff = null;
	}

	async function apply() {
		if (!target || !diff) return;
		dialogBusy = true;
		dialogError = null;
		try {
			const r = await api.vendorCatalogTemplate(target.catalog, target.entry.id, {
				allowDraft,
				expectedHead: diff.head,
				expectedCatalogCommit: diff.catalogCommit,
				replaceCatalog
			});
			message = t('katalog.vendorano', { id: target.entry.id, verzija: diff.version, commit: short(r.commit) });
			close();
			await load();
		} catch (e) {
			dialogError = describe(e);
		} finally {
			dialogBusy = false;
		}
	}

	function onkeydown(e: KeyboardEvent) {
		if (target && e.key === 'Escape') close();
	}
</script>

<svelte:window {onkeydown} />

<p class="mu intro">{t('katalog.opis')}</p>

<div class="top">
	<Btn variant="dark" disabled={busy || !sources?.length} onclick={refreshAll}>{t('katalog.osvjeziSve')}</Btn>
</div>
{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
{#if message}<div class="note info msg" role="status">{message}</div>{/if}

{#if sources}
	{#each sources as s, si (si)}
		<Panel legend={s.name} sub={`${s.url} @ ${s.ref}`}>
			<div class="meta">
				<span class="mu">
					{#if s.pinnedCommit}{t('katalog.pinan', { commit: s.pinnedCommit.slice(0, 12) })} · {:else}{t('katalog.nijePinan')} · {/if}
					{#if s.commit}
						{t('katalog.dohvaceno', { commit: short(s.commit), vrijeme: when(s.fetchedAt) })}
					{:else}
						{t('katalog.nijeDohvaceno')}
					{/if}
				</span>
				<span class="tools">
					<button type="button" class="link" disabled={busy} onclick={() => refreshOne(s.name)}>{t('katalog.osvjezi')}</button>
					<button type="button" class="link" disabled={busy} onclick={() => edit(s)}>{t('katalog.uredi')}</button>
					<button type="button" class="link" disabled={busy} onclick={() => (removing = s.name)}>{t('katalog.ukloni')}</button>
				</span>
			</div>
			{#if s.error}<div class="note bad msg" role="alert">{s.error}</div>{/if}
			{#if s.movedTo}
				{@const to = s.movedTo}
				<div class="note msg">
					{t('katalog.pomaknutOpis', { commit: to })}
					<div class="btns">
						<Btn disabled={busy} onclick={() => (repinning = { name: s.name, commit: to })}>{t('katalog.prihvatiCommit')}</Btn>
					</div>
				</div>
			{/if}
			{#if s.entries.length}
				<table class="tight">
					<thead>
						<tr>
							<th>{t('katalog.predlozak')}</th>
							<th>{t('katalog.verzija')}</th>
							<th>{t('katalog.uRepou')}</th>
							<th>{t('katalog.stanje')}</th>
							<th></th>
						</tr>
					</thead>
					<tbody>
						{#each s.entries as e, i (i)}
							{@const st = entryState(e, s.name)}
							<tr data-testid="entry-{e.id}">
								<td>
									<b>{e.name ?? e.id}</b>
									<span class="mu">{e.id}</span>
									{#if e.status === 'draft'}<Chip variant="drift">{t('katalog.uPripremi')}</Chip>{/if}
									{#if e.builtin}<Chip variant="ghost">{t('katalog.zamjenjujeUgradeni')}</Chip>{/if}
									{#if e.description}<div class="mu desc">{e.description}</div>{/if}
									{#if e.error}<div class="note bad err">{e.error}</div>{/if}
								</td>
								<td>{e.version ?? ''}</td>
								<td>
									{e.installedVersion ?? '–'}
									{#if e.modified}<span class="mu">· {t('katalog.izmijenjen')}</span>{/if}
									{#if e.commitMismatch}<span class="mu">· {t('katalog.drugiCommit')}</span>{/if}
								</td>
								<td>{t(`katalog.stanja.${st}`, { katalog: e.installedFrom ?? '' })}</td>
								<td class="act">
									{#if st === 'available'}
										<Btn disabled={busy} onclick={() => openVendor(s.name, e)}>{t('katalog.instaliraj')}</Btn>
									{:else if st === 'update' || st === 'otherCatalog'}
										<Btn variant="dark" disabled={busy} onclick={() => openVendor(s.name, e)}>{t('katalog.nadogradi')}</Btn>
									{:else if st === 'modified'}
										<Btn disabled={busy} onclick={() => openVendor(s.name, e)}>{t('katalog.vrati')}</Btn>
									{/if}
								</td>
							</tr>
						{/each}
					</tbody>
				</table>
			{:else if s.commit && !s.error}
				<p class="mu">{t('katalog.prazan')}</p>
			{/if}
		</Panel>
	{:else}
		<p class="mu">{t('katalog.nemaIzvora')}</p>
	{/each}
{/if}

<div class="add">
	<h3 class="s">{editing ? t('katalog.urediIzvor', { ime: editing }) : t('katalog.dodajIzvor')}</h3>
	<div class="field">
		<label for="cat-name">{t('katalog.ime')}<small>{t('katalog.imeOpis')}</small></label>
		<input id="cat-name" type="text" spellcheck="false" autocomplete="off" disabled={editing !== null} bind:value={name} />
	</div>
	<div class="field">
		<label for="cat-url">{t('katalog.adresa')}<small>{t('katalog.adresaOpis')}</small></label>
		<input id="cat-url" type="url" spellcheck="false" autocomplete="off" bind:value={url} />
	</div>
	<div class="field">
		<label for="cat-ref">{t('katalog.ref')}<small>{t('katalog.refOpis')}</small></label>
		<input id="cat-ref" type="text" spellcheck="false" autocomplete="off" bind:value={ref} />
	</div>
	{#if problem}<div class="note bad msg">{t(problem)}</div>{/if}
	<div class="btns">
		<Btn variant="dark" disabled={busy || !name || problem !== null} onclick={saveSource}>{t('katalog.spremiIzvor')}</Btn>
		{#if editing}<Btn onclick={resetForm}>{t('potvrda.odustani')}</Btn>{/if}
	</div>
</div>

<Confirm
	open={repinning !== null}
	message={t('katalog.prihvatiCommitPotvrda', { ime: repinning?.name ?? '', commit: repinning?.commit ?? '' })}
	confirmLabel={t('katalog.prihvatiCommitDa')}
	onconfirm={repin}
	oncancel={() => (repinning = null)}
/>
<Confirm
	open={removing !== null}
	message={t('katalog.potvrdaUklanjanja', { ime: removing ?? '' })}
	confirmLabel={t('katalog.ukloni')}
	onconfirm={removeSource}
	oncancel={() => (removing = null)}
/>

{#if target}
	<div class="scrim" use:portal>
		<div class="sh wrap">
			<div class="box" role="dialog" aria-modal="true" aria-labelledby="vendor-title">
				<h2 id="vendor-title">
					{t(target.entry.installedVersion ? 'katalog.dijalogNadogradnja' : 'katalog.dijalogInstalacija', {
						id: target.entry.id
					})}
				</h2>
				<p class="mu">
					{t('katalog.dijalogOpis', {
						katalog: target.catalog,
						od: target.entry.installedVersion ?? '–',
						do: target.entry.version ?? ''
					})}
				</p>
				{#if diff}
					<p class="mu">{t('katalog.dijalogCommit', { commit: diff.catalogCommit.slice(0, 12) })}</p>
					{#if (diff.backupHooks ?? []).length > 0}
						<div class="note" data-testid="vendor-hooks">
							<b>{t('katalog.hookovi')}</b>
							<ul>{#each diff.backupHooks ?? [] as h (h)}<li><code>{h}</code></li>{/each}</ul>
						</div>
					{/if}
					<Code title={`templates/${target.entry.id}/`} meta={short(diff.head)} text={diff.diff || t('katalog.bezRazlike')} diff />
					{#if diff.replacesCatalog}
						<label class="check">
							<input type="checkbox" bind:checked={replaceCatalog} />
							<span>{t('katalog.zamijeniKatalog', { katalog: diff.replacesCatalog })}</span>
						</label>
					{/if}
				{/if}
				{#if target.entry.status === 'draft'}
					<label class="check">
						<input type="checkbox" bind:checked={allowDraft} />
						<span>{t('katalog.koristiNacrt')}</span>
					</label>
				{/if}
				{#if blocked && blocked !== 'katalog.trebaNacrt'}<div class="note bad err">{t(blocked)}</div>{/if}
				{#if dialogError}<div class="note bad err" role="alert">{dialogError}</div>{/if}
				<div class="btns">
					<Btn variant="dark" disabled={!diff || blocked !== null || needsReplace || dialogBusy} onclick={apply}>{t('katalog.primijeni')}</Btn>
					<Btn onclick={close}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	.intro {
		font-size: 12.5px;
		margin-bottom: 14px;
	}

	.top {
		margin-bottom: 14px;
	}

	.msg {
		margin: 10px 0;
	}

	.meta {
		display: flex;
		justify-content: space-between;
		gap: 12px;
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	.tools {
		display: flex;
		gap: 12px;
	}

	.link {
		background: none;
		border: 0;
		cursor: pointer;
		text-decoration: underline;
		text-decoration-color: var(--soft);
		font-size: 12.5px;
	}

	td :global(.chip) {
		margin-inline-start: 8px;
	}

	.desc {
		font-size: 12px;
	}

	.err {
		margin-top: 6px;
		font-size: 12px;
	}

	.act {
		text-align: end;
	}

	.add {
		margin-top: 24px;
		border-top: 1px dashed var(--soft);
		padding-top: 16px;
		max-width: 640px;
	}

	h3.s {
		font-size: 13.5px;
		margin-bottom: 12px;
	}

	.scrim {
		position: fixed;
		inset: 0;
		z-index: 50;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
	}

	.wrap {
		max-width: 760px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 18px 24px 20px;
		max-height: calc(100vh - 40px);
		overflow: auto;
	}

	h2 {
		font: 600 24px/1.1 var(--cond);
		border-bottom: 2px solid var(--ink);
		padding-bottom: 8px;
		margin-bottom: 12px;
	}

	.box p {
		font-size: 12.5px;
		margin-bottom: 12px;
	}

	.check {
		display: flex;
		align-items: center;
		gap: 6px;
		margin-top: 12px;
		font-size: 13px;
	}

	.btns {
		margin-top: 14px;
	}
</style>
