<script lang="ts">
	import { onMount } from 'svelte';
	import { api, ConflictError, type ImportResponse, type NodeSummary, type SaveResponse } from '#lib/api.ts';
	import { t } from '#lib/i18n/t.ts';
	import { gb, placement } from '#lib/nodes/nodes.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import DnsWarning from '#lib/services/DnsWarning.svelte';
	import { wizardDomain } from '#lib/services/settings.ts';
	import { refreshStatus, session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Panel from '#lib/ui/Panel.svelte';

	let step = $state(1);

	let name = $state('');
	let compose = $state('');
	let preview = $state<ImportResponse | null>(null);
	let previewError = $state<unknown>(null);

	let subdomain = $state('');
	let node = $state('');

	let message = $state('');
	let apply = $state(true);

	let busy = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);

	const base = $derived(session.status?.baseDomain ?? '');
	/** nodeovi s RAM-om za preporuku smještaja; bez popisa (greška) ostaju imena iz stanja */
	let summaries = $state<NodeSummary[] | null>(null);
	const place = $derived(summaries ? placement(summaries, session.status?.allowServicesOnEdge ?? false) : null);
	const nodes = $derived(place ? place.choices.map((c) => c.name) : (session.status?.nodes ?? []));
	const selectedEdge = $derived(place?.choices.find((c) => c.name === node)?.edge ?? false);
	const selectedCordoned = $derived(place?.choices.find((c) => c.name === node)?.cordoned ?? false);
	const anyCordoned = $derived(place?.choices.some((c) => c.cordoned) ?? false);

	function choiceLabel(name: string): string {
		const c = place?.choices.find((x) => x.name === name);
		if (!c) return name;
		const ram = c.freeMb === null ? t('smjestaj.ramNepoznat') : t('smjestaj.slobodno', { n: gb(c.freeMb) });
		const rec = name === place?.recommended ? ` · ${t('smjestaj.preporuka')}` : '';
		const off = c.cordoned ? ` · ${t('smjestaj.iskljucen')}` : '';
		return `${name}${c.edge ? ' (edge)' : ''} · ${ram}${rec}${off}`;
	}
	const steps = [
		{ n: 1, title: 'novi.korak1', desc: 'novi.korak1Opis' },
		{ n: 2, title: 'novi.korak2', desc: 'novi.korak2Opis' },
		{ n: 3, title: 'novi.korak3', desc: 'novi.korak3Opis' }
	];

	onMount(async () => {
		api.nodes().then(
			(ns) => (summaries = Array.isArray(ns) ? ns : null),
			() => (summaries = null)
		);
		if (!session.status) await refreshStatus();
	});

	async function runPreview() {
		busy = true;
		preview = null;
		previewError = null;
		try {
			preview = await api.importCompose(name.trim(), compose);
			if (!subdomain && preview.exposedContainer) subdomain = name.trim();
		} catch (e) {
			previewError = e;
		} finally {
			busy = false;
		}
	}

	function toStep2() {
		if (!node) node = place?.recommended ?? nodes[0] ?? '';
		step = 2;
	}

	/** Bez točke poddomena bazne domene, s točkom cijela domena (vlastita; `.<bazna>` joj se ne dodaje). */
	function domainOf(p: ImportResponse | null): string | null {
		return p?.exposedContainer && p.exposedPort ? wizardDomain(subdomain, base) : null;
	}

	async function toStep3() {
		if (!message) message = t('novi.porukaZadana', { ime: name.trim() });
		// pregled za izabrani node: prikazani compose je onaj koji se commita (na ne-edge nodeu objava na wg IP-u)
		busy = true;
		saveError = null;
		try {
			preview = await api.importCompose(name.trim(), compose, node, domainOf(preview));
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
		step = 3;
	}

	async function create() {
		if (!preview) return;
		busy = true;
		result = null;
		saveError = null;
		const svc = name.trim();
		const expose =
			preview.exposedContainer && preview.exposedPort
				? { container: preview.exposedContainer, port: preview.exposedPort }
				: null;
		try {
			result = await api.save(svc, {
				spec: { name: svc, node, domain: domainOf(preview), expose },
				compose: preview.compose,
				env: preview.env,
				message,
				apply,
				expectedHead: session.status?.head ?? null,
				create: true
			});
			await refreshStatus();
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}
</script>

<div class="ph">
	<div>
		<div class="crumb">{t('novi.mrvice')}</div>
		<h1>{t('novi.naslov')}</h1>
	</div>
	<span class="sp"></span>
	<a class="u" href="/">{t('novi.odustani')}</a>
</div>

<div class="wz">
	{#each steps as s (s.n)}
		<div class:on={step === s.n} class:done={step > s.n}><b>{t(s.title)}</b>{t(s.desc)}</div>
	{/each}
</div>

{#if step === 1}
	<div class="gm">
		<div class="stack">
			<Panel legend={t('novi.compose')}>
				<div class="field">
					<label for="nm">{t('novi.ime')}<small>{t('novi.imeOpis')}</small></label>
					<input id="nm" type="text" bind:value={name} autocomplete="off" />
				</div>
				<p class="mu desc">{t('novi.composeOpis')}</p>
				<textarea class="ed" spellcheck="false" aria-label={t('novi.compose')} bind:value={compose}></textarea>
				<div class="btns row">
					<Btn disabled={busy || !name.trim() || !compose.trim()} onclick={runPreview}
						>{busy ? t('novi.pregledavam') : t('novi.pregledaj')}</Btn
					>
					<Btn variant="primary" disabled={!preview} onclick={toStep2}>{t('novi.dalje')}</Btn>
				</div>
				<SaveFeedback result={null} error={previewError} />
			</Panel>
		</div>
		{#if preview}
			<div class="stack">
				<Panel legend={t('novi.biljeske')}>
					{#if preview.notes.length === 0}
						<p class="mu">{t('novi.bezBiljeski')}</p>
					{:else}
						<ul class="notes">
							{#each preview.notes as n, i (i)}<li>{n}</li>{/each}
						</ul>
					{/if}
				</Panel>
				{#if preview.env.length > 0}
					<Panel legend={t('novi.env')}>
						{#each preview.env as e (e.key)}
							<div class="att">
								<span></span>
								<code>{e.key}</code>
								<span>
									{#if e.secret}<Chip variant="ghost">{t('servis.tajnaSkrivena')}</Chip>{:else}{e.value}{/if}
								</span>
							</div>
						{/each}
					</Panel>
				{/if}
			</div>
			<div class="full">
				<Code title={t('novi.rezultat')} text={preview.compose} />
			</div>
		{/if}
	</div>
{:else if step === 2}
	<Panel legend={t('novi.korak2')}>
		<div class="field">
			<label for="nm2">{t('novi.ime')}<small>{t('novi.imeOpis')}</small></label>
			<input id="nm2" type="text" bind:value={name} autocomplete="off" />
		</div>
		<div class="field">
			<label for="sub">{t('novi.poddomena')}<small>{t('novi.poddomenaOpis')}</small></label>
			<div class="inl">
				<input id="sub" type="text" bind:value={subdomain} disabled={!preview?.exposedContainer} />
				{#if !subdomain.includes('.')}<span>.{base}</span>{/if}
			</div>
		</div>
		<DnsWarning domain={domainOf(preview)} />
		<div class="field">
			<label for="ex">{t('novi.izlozeni')}</label>
			<span id="ex">
				{#if preview?.exposedContainer}
					<code>{preview.exposedContainer}:{preview.exposedPort}</code>
				{:else}
					<span class="mu">{t('novi.bezIzlaganja')}</span>
				{/if}
			</span>
		</div>
		<div class="field">
			<label for="nd">{t('novi.node')}</label>
			<div>
				<select id="nd" bind:value={node}>
					{#each nodes as n (n)}<option value={n}>{choiceLabel(n)}</option>{/each}
				</select>
				{#if selectedCordoned}
					<div class="note place">{t('smjestaj.iskljucenUpozorenje', { node })}</div>
				{:else if anyCordoned}
					<p class="mu hint">{t('smjestaj.iskljucenaPreporuka')}</p>
				{/if}
				{#if selectedEdge}
					<div class="note place">{t('smjestaj.edgeUpozorenje')}</div>
				{:else if place?.edgeExcluded}
					<p class="mu hint">{t('smjestaj.edgeIskljucen', { edge: place.edgeExcluded })}</p>
				{/if}
			</div>
		</div>
		<div class="btns row">
			<Btn onclick={() => (step = 1)}>{t('novi.natrag')}</Btn>
			<Btn variant="primary" disabled={!name.trim() || !node || busy} onclick={toStep3}>{t('novi.dalje')}</Btn>
		</div>
	</Panel>
{:else}
	<div class="gm">
		<Panel legend={t('novi.korak3')}>
			<div class="field">
				<label for="msg">{t('novi.poruka')}</label>
				<input id="msg" type="text" bind:value={message} />
			</div>
			<div class="field">
				<span></span>
				<label class="check"><input type="checkbox" bind:checked={apply} /> {t('novi.primijeni')}</label>
			</div>
			<div class="btns row">
				<Btn onclick={() => (step = 2)} disabled={busy}>{t('novi.natrag')}</Btn>
				<Btn variant="primary" disabled={busy || !message.trim() || result !== null} onclick={create}
					>{busy ? t('servis.spremam') : t('novi.stvori')}</Btn
				>
			</div>
			<div class="stack fb">
				<SaveFeedback {result} error={saveError} />
				{#if saveError instanceof ConflictError}
					<Btn onclick={refreshStatus}>{t('servis.ucitajNovo')}</Btn>
				{/if}
				{#if result}
					<Btn variant="dark" href="/services/{name.trim()}">{t('novi.otvori')}</Btn>
				{/if}
			</div>
		</Panel>
		{#if preview}
			<Code title="services/{name.trim()}/compose.yml" text={preview.compose} />
		{/if}
	</div>
{/if}

<style>
	.desc {
		font-size: 12.5px;
		margin: 12px 0 10px;
	}

	textarea.ed {
		min-height: 360px;
	}

	.row {
		margin: 16px 0 4px;
	}

	.notes {
		margin-left: 18px;
		font-size: 13px;
		display: grid;
		gap: 4px;
	}

	.full {
		grid-column: 1 / -1;
	}

	.check {
		display: flex;
		gap: 10px;
		align-items: center;
		cursor: pointer;
	}

	.check input {
		width: 16px;
		height: 16px;
		accent-color: var(--ink);
	}

	.fb {
		gap: 14px;
		margin-top: 16px;
	}

	.fb:empty {
		display: none;
	}

	.place {
		margin-top: 8px;
	}

	.hint {
		font-size: 12px;
		margin-top: 6px;
	}
</style>
