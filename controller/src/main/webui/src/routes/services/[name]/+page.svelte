<script lang="ts">
	import { page } from '$app/state';
	import {
		api,
		ApiError,
		ConflictError,
		type EnvEntry,
		type SaveResponse,
		type ServiceDetail,
		type ServiceSummary
	} from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import SaveFeedback from '#lib/SaveFeedback.svelte';
	import { refreshStatus } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Led from '#lib/ui/Led.svelte';
	import Tabs from '#lib/ui/Tabs.svelte';

	/** Redak .env forme; za postojeću tajnu prazna vrijednost znači "bez promjene". */
	interface EnvRow {
		key: string;
		value: string;
		secret: boolean;
		existing: boolean;
	}

	const SECRET_KEY = /PASS|SECRET|KEY|TOKEN/i;

	const name = $derived(page.params.name ?? '');

	let detail = $state<ServiceDetail | null>(null);
	let summary = $state<ServiceSummary | null>(null);
	let loadError = $state<string | null>(null);
	let tab = $state('pregled');

	let draft = $state('');
	let composeMessage = $state('');
	let envRows = $state<EnvRow[]>([]);
	let envMessage = $state('');

	let busy = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);

	const dirty = $derived(detail !== null && draft !== detail.compose);
	const led = { ok: 'ok', drift: 'drift', 'apply-failed': 'err' } as const;

	$effect(() => {
		load(name);
	});

	// ishod spremanja odnosi se na karticu na kojoj je nastao
	$effect(() => {
		void tab;
		result = null;
		saveError = null;
	});

	async function load(n: string) {
		loadError = null;
		try {
			const [d, all] = await Promise.all([api.service(n), api.services()]);
			detail = d;
			summary = all.find((s) => s.name === n) ?? null;
			resetDrafts(d);
		} catch (e) {
			detail = null;
			loadError =
				e instanceof ApiError && e.status === 404
					? t('servis.nePostoji', { ime: n })
					: t('greska.opcenito', { poruka: e instanceof Error ? e.message : String(e) });
		}
	}

	function resetDrafts(d: ServiceDetail) {
		draft = d.compose;
		composeMessage = t('servis.porukaZadana', { ime: d.spec.name });
		envMessage = t('servis.porukaEnv', { ime: d.spec.name });
		envRows = d.env.map((e) => ({ key: e.key, value: e.value ?? '', secret: e.secret, existing: true }));
	}

	function envForSave(): EnvEntry[] {
		return envRows
			.filter((r) => r.key.trim() !== '')
			.map((r) => {
				const secret = r.existing ? r.secret : SECRET_KEY.test(r.key);
				const keep = secret && r.existing && r.value === '';
				return { key: r.key.trim(), value: keep ? null : r.value, secret };
			});
	}

	/** Uneseni tekst ostaje u formi i kad spremanje ne uspije (409, 422). */
	async function save(compose: string, env: EnvEntry[] | null, message: string) {
		if (!detail) return;
		busy = true;
		result = null;
		saveError = null;
		try {
			result = await api.save(name, {
				spec: detail.spec,
				compose,
				env,
				message,
				apply: true,
				expectedHead: detail.head
			});
			const fresh = await api.service(name);
			detail = fresh;
			if (env !== null) {
				resetDrafts(fresh);
			}
			await refreshStatus();
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}

	async function reloadAfterConflict() {
		result = null;
		saveError = null;
		await load(name);
		await refreshStatus();
	}

	function addEnvRow() {
		envRows.push({ key: '', value: '', secret: false, existing: false });
	}

	function removeEnvRow(i: number) {
		envRows.splice(i, 1);
	}

	const tabs = [
		{ id: 'pregled', label: t('servis.karticaPregled') },
		{ id: 'compose', label: t('servis.karticaCompose') },
		{ id: 'env', label: t('servis.karticaEnv') }
	];
</script>

{#snippet feedback()}
	<SaveFeedback {result} error={saveError} />
	{#if saveError instanceof ConflictError}
		<Btn onclick={reloadAfterConflict}>{t('servis.ucitajNovo')}</Btn>
	{/if}
{/snippet}

<div class="ph">
	<div>
		<div class="crumb"><a class="u" href="/services">{t('servis.mrvice', { ime: name })}</a></div>
		<h1>
			{#if summary}<Led state={led[summary.state]} />{/if}
			{name}
		</h1>
	</div>
	{#if detail}
		<div class="meta">
			{#if detail.spec.domain}<b>{detail.spec.domain}</b>, {/if}
			{t('servis.meta', { node: detail.spec.node, n: summary?.containers.length ?? 0 })}
		</div>
	{/if}
</div>

{#if loadError}
	<div class="note bad" role="alert">{loadError}</div>
{:else if detail}
	<Tabs {tabs} bind:active={tab}>
		{#if tab === 'pregled'}
			<div class="g2">
				<dl class="dl2">
					<dt>{t('servis.node')}</dt>
					<dd>{detail.spec.node}</dd>
					<dt>{t('servis.domena')}</dt>
					<dd>{detail.spec.domain ?? t('servisi.bezDomene')}</dd>
					<dt>{t('servis.izlozen')}</dt>
					<dd>
						{#if detail.spec.expose}{detail.spec.expose.container}:{detail.spec.expose.port}{:else}—{/if}
					</dd>
					<dt>{t('servis.commit')}</dt>
					<dd><code>{short(detail.head)}</code></dd>
				</dl>
				<div>
					<h3 class="s">{t('servis.kontejneri')}</h3>
					<table class="tight">
						<thead>
							<tr>
								<th>{t('servis.kontejneri')}</th>
								<th>{t('servis.slika')}</th>
								<th>{t('servis.backup')}</th>
							</tr>
						</thead>
						<tbody>
							{#each summary?.containers ?? [] as c (c.name)}
								<tr>
									<td>
										<b>{c.name}</b>
										{#if detail.spec.expose?.container === c.name}<Chip variant="dark">{t('servis.izlozen')}</Chip>{/if}
									</td>
									<td>{c.image}</td>
									<td><Chip variant="ghost">{c.backup}</Chip></td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			</div>
		{:else if tab === 'compose'}
			<div class="gm">
				<Code
					title="services/{name}/compose.yml"
					meta={dirty ? t('servis.izmijenjeno') : t('servis.bezIzmjena')}
				>
					<textarea class="ed" spellcheck="false" aria-label="compose.yml" bind:value={draft}></textarea>
				</Code>
				<div class="side">
					<div class="note info">{t('servis.composeOpis')}</div>
					<label class="lbl" for="cmsg">{t('servis.porukaCommita')}</label>
					<input id="cmsg" type="text" bind:value={composeMessage} />
					<div class="btns">
						<Btn variant="primary" disabled={busy || !composeMessage.trim()} onclick={() => save(draft, null, composeMessage)}
							>{busy ? t('servis.spremam') : t('servis.spremi')}</Btn
						>
					</div>
					{@render feedback()}
				</div>
			</div>
		{:else}
			<div class="gm">
				<div>
					<p class="mu desc">{t('servis.envOpis')}</p>
					{#if envRows.length === 0}
						<p class="empty">{t('servis.envPrazno')}</p>
					{:else}
						<table class="tight env">
							<thead>
								<tr>
									<th>{t('servis.envKljuc')}</th>
									<th>{t('servis.envVrijednost')}</th>
									<th></th>
								</tr>
							</thead>
							<tbody>
								{#each envRows as row, i (i)}
									<tr>
										<td>
											{#if row.existing}
												<code>{row.key}</code>
											{:else}
												<input type="text" aria-label={t('servis.envKljuc')} bind:value={row.key} />
											{/if}
											{#if row.secret}<Chip variant="ghost">{t('servis.envTajna')}</Chip>{/if}
										</td>
										<td>
											{#if row.secret && row.existing}
												<input
													type="password"
													autocomplete="new-password"
													placeholder={t('servis.tajnaSkrivena')}
													aria-label={row.key}
													bind:value={row.value}
												/>
											{:else}
												<input type="text" aria-label={row.key || t('servis.envVrijednost')} bind:value={row.value} />
											{/if}
										</td>
										<td><button type="button" class="u rm" onclick={() => removeEnvRow(i)}>{t('servis.envUkloni')}</button></td>
									</tr>
								{/each}
							</tbody>
						</table>
					{/if}
					<div class="btns add"><Btn onclick={addEnvRow}>{t('servis.envDodaj')}</Btn></div>
				</div>
				<div class="side">
					<label class="lbl" for="emsg">{t('servis.porukaCommita')}</label>
					<input id="emsg" type="text" bind:value={envMessage} />
					<div class="btns">
						<Btn variant="primary" disabled={busy || !envMessage.trim()} onclick={() => detail && save(detail.compose, envForSave(), envMessage)}
							>{busy ? t('servis.spremam') : t('servis.spremi')}</Btn
						>
					</div>
					{@render feedback()}
				</div>
			</div>
		{/if}
	</Tabs>
{/if}

<style>
	h1 :global(.led) {
		width: 14px;
		height: 14px;
		vertical-align: 6px;
		margin-right: 6px;
	}

	.dl2 {
		display: grid;
		grid-template-columns: 150px 1fr;
		row-gap: 8px;
		column-gap: 14px;
		font-size: 13px;
		align-content: start;
	}

	.dl2 dt {
		color: var(--mu);
	}

	h3.s {
		font-size: 14px;
		margin-bottom: 8px;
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
		min-height: 520px;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	.env td {
		vertical-align: middle;
	}

	.env td:first-child {
		white-space: nowrap;
		width: 34%;
	}

	.env td :global(.chip) {
		margin-left: 6px;
	}

	.rm {
		background: none;
		border: 0;
		font-size: 12px;
		color: var(--mu);
	}

	.add {
		margin-top: 14px;
	}
</style>
