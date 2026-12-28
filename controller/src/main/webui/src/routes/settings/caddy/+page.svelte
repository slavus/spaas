<script lang="ts">
	import {
		api,
		ConflictError,
		describe,
		ValidationError,
		type CaddyBlock,
		type CaddyManual,
		type CommitInfo,
		type Drift,
		type ExternalCaddyView,
		type RouteSaved
	} from '#lib/api.ts';
	import ExternalCaddy from '#lib/caddy/ExternalCaddy.svelte';
	import DriftBanner from '#lib/services/DriftBanner.svelte';
	import { blockTitle, conversions, kindLabel, routeName, savedMessage } from '#lib/caddy.ts';
	import { short, when } from '#lib/format.ts';
	import { sourceLabel } from '#lib/history.ts';
	import { t } from '#lib/i18n/t.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';

	/** Postavke → Caddy: ručni dio Caddyfilea po blokovima, conf datoteke, generirani dio i povijest. */
	let data = $state<CaddyManual | null>(null);
	/** korisnikov Caddy (`caddy.mode: external`): ručnog dijela tada nema */
	let external = $state<ExternalCaddyView | null>(null);
	let history = $state<CommitInfo[]>([]);
	/** drift Caddyfilea na edgeu (ručna izmjena na edgeu); null kad ga nema */
	let drift = $state<Drift | null>(null);
	let error = $state<string | null>(null);
	let message = $state<string | null>(null);
	let warnings = $state<string[]>([]);
	let busy = $state(false);

	/**
	 * što se uređuje: blok (indeks i tekst kakav je bio pri otvaranju, sha256 ide u zahtjev), cijeli ručni dio ili
	 * conf datoteka
	 */
	type Editing =
		| { kind: 'block'; index: number; text: string; sha256: string }
		| { kind: 'all' }
		| { kind: 'conf'; path: string };
	let editing = $state<Editing | null>(null);
	let draft = $state('');
	/** cijeli ručni dio ili conf datoteka promijenjeni su nakon otvaranja: spremanje traži izričitu potvrdu */
	let stale = $state(false);

	/** otvoren obrazac pretvaranja (blok kakav je bio pri otvaranju) */
	let converting = $state<{ index: number; to: 'route' | 'service'; text: string; sha256: string } | null>(null);
	let convName = $state('');
	let convService = $state('');
	let convPrivate = $state(false);

	$effect(() => {
		load();
	});

	async function load() {
		try {
			const x = await api.externalCaddy();
			external = x.enabled ? x : null;
			const [m, h, d] = await Promise.all([
				external ? null : api.caddyManual(),
				api.caddyHistory(),
				// drift je dodatak stranici: njegova greška ne skriva ručni dio
				api.drift().catch(() => [] as Drift[])
			]);
			data = m;
			history = h.commits;
			drift = (Array.isArray(d) ? d : []).find((x) => x.kind === 'caddy') ?? null;
		} catch (e) {
			error = describe(e);
		}
	}

	/** banner nestaje s driftom, pa ishod ostaje u poruci stranice */
	async function driftResolved(result?: string) {
		reset();
		message = result ? `${t('caddy.driftRijesen')} ${result}` : t('caddy.driftRijesen');
		await load();
	}

	function reset() {
		error = null;
		message = null;
		warnings = [];
	}

	function editBlock(b: CaddyBlock) {
		reset();
		converting = null;
		stale = false;
		editing = { kind: 'block', index: b.index, text: b.text, sha256: b.sha256 };
		draft = b.text;
	}

	function editAll() {
		reset();
		converting = null;
		stale = false;
		editing = { kind: 'all' };
		draft = data?.text ?? '';
	}

	async function editConf(path: string) {
		reset();
		converting = null;
		try {
			const c = await api.caddyConf(path);
			stale = false;
			editing = { kind: 'conf', path };
			draft = c.text;
		} catch (e) {
			error = describe(e);
		}
	}

	function startConvert(b: CaddyBlock, to: 'route' | 'service') {
		reset();
		editing = null;
		converting = { index: b.index, to, text: b.text, sha256: b.sha256 };
		convName = routeName(b.conversion.domain);
		convService = b.conversion.services[0] ?? '';
		convPrivate = false;
	}

	async function run(action: () => Promise<RouteSaved>) {
		if (!data) return;
		busy = true;
		reset();
		try {
			const r = await action();
			message = savedMessage(r);
			warnings = r.warnings ?? [];
			editing = null;
			converting = null;
			await load();
		} catch (e) {
			if (e instanceof ConflictError) await afterConflict();
			else error = e instanceof ValidationError ? e.violations.map((v) => v.message).join('\n') : describe(e);
		} finally {
			busy = false;
		}
	}

	/** blok na indeksu nakon ponovnog učitavanja, samo ako mu je tekst isti kao pri otvaranju */
	const sameBlock = (index: number, text: string) => data?.blocks.find((b) => b.index === index)?.text === text;

	/**
	 * 409 (HEAD se pomaknuo ili BLOCK_CHANGED): ponovno učitavanje, a obrazac bloka ostaje otvoren samo ako je na tom
	 * indeksu isti blok (inače bi spremanje prepisalo drugi blok). Cijeli ručni dio i conf datoteka zadržavaju tekst,
	 * ali spremanje traži izričitu potvrdu.
	 */
	async function afterConflict() {
		await load();
		const e = editing;
		const c = converting;
		if (e?.kind === 'block' || c) {
			const index = e?.kind === 'block' ? e.index : c!.index;
			const text = e?.kind === 'block' ? e.text : c!.text;
			if (sameBlock(index, text)) {
				error = t('caddy.blokIsti');
			} else {
				editing = null;
				converting = null;
				error = t('caddy.blokPromijenjen', { broj: index + 1 });
			}
		} else if (e) {
			stale = true;
			error = t('caddy.zastarjelo');
		}
	}

	async function discardStale() {
		const e = editing;
		stale = false;
		reset();
		if (e?.kind === 'all') draft = data?.text ?? '';
		else if (e?.kind === 'conf') await editConf(e.path);
	}

	function save() {
		const e = editing;
		const head = data?.head ?? '';
		if (!e) return;
		stale = false;
		if (e.kind === 'block') run(() => api.saveCaddyBlock(e.index, draft, e.sha256, head));
		else if (e.kind === 'all') run(() => api.saveCaddyManual(draft, head));
		else run(() => api.saveCaddyConf(e.path, draft, head));
	}

	function convert() {
		const c = converting;
		if (!c || !data) return;
		const head = data.head;
		// linije koje nestaju prikazane su uz gumb „Pretvori“, pa je klik njihova potvrda
		const dropped = data.blocks.find((b) => b.index === c.index)?.conversion.dropped ?? [];
		run(() =>
			api.convertCaddyBlock(c.index, {
				to: c.to,
				name: c.to === 'route' ? convName.trim() : null,
				service: c.to === 'service' ? convService : null,
				via: c.to === 'route' ? 'direct' : null,
				allowPrivate: c.to === 'route' && convPrivate,
				expectedHead: head,
				acceptDropped: dropped.length > 0,
				expectedBlock: c.sha256
			})
		);
	}

	const editingBlock = (b: CaddyBlock) => editing?.kind === 'block' && editing.index === b.index;
</script>

{#snippet editor(label: string)}
	<div class="code">
		<div class="fh"><span>{label}</span></div>
		<textarea class="ed" spellcheck="false" aria-label={label} disabled={busy} bind:value={draft}></textarea>
	</div>
	<div class="btns acts">
		<Btn variant={stale ? 'danger' : 'primary'} disabled={busy} onclick={save}
			>{busy ? t('caddy.spremam') : stale ? t('caddy.ipakSpremi') : t('caddy.spremi')}</Btn
		>
		{#if stale}<Btn disabled={busy} onclick={discardStale}>{t('caddy.ucitajNovu')}</Btn>{/if}
		<Btn disabled={busy} onclick={() => ((editing = null), (stale = false))}>{t('caddy.odustani')}</Btn>
	</div>
{/snippet}

<div class="cad">
	{#if external}
		<h3 class="s">{t('caddy.vlastitiNaslov')}</h3>
	{:else}
		<h3 class="s">{t('caddy.naslov')}</h3>
		<p class="note info intro" role="note">{t('caddy.opis')}</p>
		<p class="mu small">{t('caddy.postupno')}</p>
	{/if}

	{#if drift}
		{#key drift.detectedAt + drift.diff}
			<DriftBanner
				kind="caddy"
				service={drift.subject}
				diff={drift.diff}
				files={drift.files}
				acceptBlocked={drift.acceptBlocked}
				blocked={drift.blocked ?? {}}
				onresolved={driftResolved}
			/>
		{/key}
	{/if}

	{#if message}<div class="note info msg" role="status">{message}</div>{/if}
	{#if warnings.length > 0}
		<div class="note msg" role="status"><ul>{#each warnings as w, i (i)}<li>{w}</li>{/each}</ul></div>
	{/if}
	{#if error}<div class="note bad msg pre" role="alert">{error}</div>{/if}

	{#if external}
		<ExternalCaddy container={external.container ?? ''} mode="settings" view={external} />
	{/if}

	{#if data}
		{#if data.parseError}
			<div class="note bad msg" role="alert">{t('caddy.neRasclanjuje', { greska: data.parseError })}</div>
		{/if}

		{#if data.blocks.length === 0 && !data.parseError}
			<p class="mu">{t('caddy.prazno')}</p>
		{/if}

		<ul class="blocks">
			{#each data.blocks as b (b.index)}
				{@const can = conversions(b)}
				<li class="blk" data-kind={b.kind}>
					<div class="bh">
						<Chip variant={b.kind === 'SITE' ? 'primary' : 'ghost'}>{kindLabel(b.kind)}</Chip>
						<b class="bt">{blockTitle(b)}</b>
						<span class="mu small">{t('caddy.linije', { od: b.startLine, do: b.endLine })}</span>
						<span class="sp"></span>
						<button type="button" class="link" disabled={busy} onclick={() => editBlock(b)}>{t('caddy.uredi')}</button>
						{#if can.route}
							<button type="button" class="link" disabled={busy} onclick={() => startConvert(b, 'route')}
								>{t('caddy.pretvoriURutu')}</button
							>
						{/if}
						{#if can.service}
							<button type="button" class="link" disabled={busy} onclick={() => startConvert(b, 'service')}
								>{t('caddy.veziNaServis')}</button
							>
						{/if}
					</div>
					{#if b.kind === 'SITE' && !b.conversion.ok && b.conversion.reason}
						<p class="mu small why">{t('caddy.nePretvara', { razlog: b.conversion.reason })}</p>
					{/if}

					{#if editingBlock(b)}
						{@render editor(blockTitle(b))}
					{:else}
						<pre class="txt">{b.text}</pre>
					{/if}

					{#if converting?.index === b.index}
						<div class="conv">
							{#if converting.to === 'route'}
								<p>{t('caddy.pretvaranjeRuta', { domena: b.conversion.domain ?? '', upstream: b.conversion.upstream ?? '' })}</p>
								<label class="fld"
									><span>{t('caddy.imeRute')}</span><input type="text" spellcheck="false" bind:value={convName} /></label
								>
								<label class="chk"><input type="checkbox" bind:checked={convPrivate} /> {t('caddy.privatna')}</label>
							{:else}
								<p>{t('caddy.pretvaranjeServis', { domena: b.conversion.domain ?? '', upstream: b.conversion.upstream ?? '' })}</p>
								<label class="fld"
									><span>{t('caddy.servis')}</span>
									<select bind:value={convService}>
										{#each b.conversion.services as s (s)}<option value={s}>{s}</option>{/each}
									</select></label
								>
							{/if}
							{#if b.conversion.dropped.length > 0}
								<p class="note small">{t('caddy.gubiSe', { linije: b.conversion.dropped.join('; ') })}</p>
							{/if}
							<div class="btns acts">
								<Btn
									variant="primary"
									disabled={busy || (converting.to === 'route' ? !convName.trim() : !convService)}
									onclick={convert}>{t('caddy.pretvori')}</Btn
								>
								<Btn disabled={busy} onclick={() => (converting = null)}>{t('caddy.odustani')}</Btn>
							</div>
						</div>
					{/if}
				</li>
			{/each}
		</ul>

		<div class="btns acts">
			{#if editing?.kind !== 'all'}<Btn disabled={busy} onclick={editAll}>{t('caddy.urediCijeli')}</Btn>{/if}
		</div>
		{#if editing?.kind === 'all'}
			{@render editor(t('caddy.cijeli'))}
		{/if}

		<h3 class="s">{t('caddy.conf')}</h3>
		<p class="mu small">{t('caddy.confOpis')}</p>
		{#if data.confFiles.length === 0}
			<p class="mu">{t('caddy.confPrazno')}</p>
		{:else}
			<ul class="conf">
				{#each data.confFiles as f (f)}
					<li>
						<code>caddy/conf/{f}</code>
						<button type="button" class="link" disabled={busy} onclick={() => editConf(f)}>{t('caddy.uredi')}</button>
					</li>
				{/each}
			</ul>
		{/if}
		{#if editing?.kind === 'conf'}
			{@render editor(`caddy/conf/${editing.path}`)}
		{/if}

		<h3 class="s">{t('caddy.generirano')}</h3>
		<p class="mu small">{t('caddy.generiranoOpis')}</p>
		<Code title="caddy/Caddyfile" meta={t('caddy.generirano')} text={data.generatedPreview} />

		<h3 class="s">{t('caddy.povijest')}</h3>
		{#if history.length === 0}
			<p class="mu">{t('caddy.povijestPrazno')}</p>
		{:else}
			<ul class="hist">
				{#each history as c (c.id)}
					<li>
						<a href="/history?commit={c.id}"><code>{short(c.id)}</code></a>
						<span>{c.message}</span>
						<span class="mu small">{c.author} · {when(c.time)} · {sourceLabel(c.source)}</span>
					</li>
				{/each}
			</ul>
		{/if}
	{/if}
</div>

<style>
	.cad {
		max-width: 980px;
	}

	.intro {
		margin-bottom: 8px;
	}

	.small {
		font-size: 12px;
	}

	.msg {
		margin: 12px 0;
	}

	.pre {
		white-space: pre-line;
	}

	.blocks,
	.conf,
	.hist {
		list-style: none;
		border-top: 2px solid var(--ink);
		margin: 12px 0 18px;
	}

	.blk {
		border-bottom: 1px dashed var(--soft);
		padding: 10px 0;
	}

	.bh {
		display: flex;
		gap: 10px;
		align-items: center;
		flex-wrap: wrap;
	}

	.bt {
		font-weight: 600;
		word-break: break-all;
	}

	.sp {
		flex: 1;
	}

	.why {
		margin: 4px 0 0;
	}

	.txt {
		margin: 8px 0 0;
		padding: 8px 12px;
		background: var(--scr);
		color: var(--scrmu);
		font-size: 12.5px;
		overflow-x: auto;
		white-space: pre;
	}

	.code {
		background: var(--scr);
		border: 2px solid var(--ink);
		margin-top: 8px;
	}

	.fh {
		padding: 8px 14px;
		border-bottom: 1px solid var(--scr2);
		color: var(--scrmu);
		font-size: 12.5px;
	}

	textarea.ed {
		border: 0;
		width: 100%;
		min-height: 260px;
		display: block;
	}

	.acts {
		margin-top: 10px;
		align-items: center;
	}

	.conv {
		margin-top: 10px;
		padding: 10px 12px;
		border: 1px solid var(--soft);
		display: grid;
		gap: 8px;
	}

	.fld {
		display: grid;
		gap: 4px;
		font-size: 12px;
		max-width: 360px;
	}

	.chk {
		font-size: 12.5px;
		display: flex;
		gap: 6px;
		align-items: center;
	}

	.conf li,
	.hist li {
		border-bottom: 1px dashed var(--soft);
		padding: 8px 0;
		display: flex;
		gap: 10px;
		align-items: baseline;
		flex-wrap: wrap;
	}
</style>
