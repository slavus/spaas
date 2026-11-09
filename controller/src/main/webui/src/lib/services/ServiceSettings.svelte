<script lang="ts">
	import { untrack } from 'svelte';
	import {
		api,
		ConflictError,
		type ContainerInfo,
		type NodeSummary,
		type SaveResponse,
		type ServiceDetail
	} from '../api';
	import { t } from '../i18n/t';
	import SaveFeedback from '../SaveFeedback.svelte';
	import Btn from '../ui/Btn.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import Slider from '../ui/Slider.svelte';
	import {
		initialSettings,
		limitBounds,
		rebaseSettings,
		routeChanged,
		settingsChanged,
		settingsRequest,
		validPort,
		type SettingsDraft
	} from './settings';

	/**
	 * Kartica Postavke usklađenog servisa: domena, izloženi kontejner i limiti po kontejneru. Sprema se kroz
	 * PUT /settings (app.yml i limiti u composeu, jedan commit s primjenom); promjena rute traži potvrdu.
	 */
	interface Props {
		service: string;
		detail: ServiceDetail;
		containers: ContainerInfo[];
		baseDomain: string;
		/** nakon spremanja ili ponovnog učitavanja: svježi detalj servisa (novi HEAD, compose) */
		onsaved: (fresh: ServiceDetail) => void;
	}

	let { service, detail, containers, baseDomain, onsaved }: Props = $props();

	let node = $state<NodeSummary | null>(null);
	// osnova je detalj pri otvaranju kartice (roditelj je ključa po servisu); nakon spremanja osnova je spremljeni nacrt
	let initial = $state<SettingsDraft>(untrack(() => initialSettings(detail, containers, baseDomain)));
	let draft = $state<SettingsDraft>(untrack(() => initialSettings(detail, containers, baseDomain)));
	let head = $state(untrack(() => detail.head));

	let busy = $state(false);
	let result = $state<SaveResponse | null>(null);
	let saveError = $state<unknown>(null);
	let confirmRoute = $state(false);

	const dirty = $derived(settingsChanged(draft, initial));
	const portOk = $derived(validPort(draft.port));
	const bounds = $derived(
		Object.fromEntries(Object.entries(initial.limits).map(([c, l]) => [c, limitBounds(node, l)]))
	);
	const known = $derived(Object.values(bounds).every((b) => b.known));

	$effect(() => {
		loadNode(detail.spec.node);
	});

	async function loadNode(name: string) {
		try {
			node = (await api.nodes()).find((n) => n.name === name) ?? null;
		} catch {
			node = null; // bez noda klizači koriste procjenu, a kontroler provjerava donju granicu
		}
	}

	function onsave() {
		if (routeChanged(draft, initial)) confirmRoute = true;
		else save();
	}

	async function save() {
		confirmRoute = false;
		busy = true;
		result = null;
		saveError = null;
		try {
			result = await api.saveSettings(service, settingsRequest(draft, initial, baseDomain, head));
		} catch (e) {
			saveError = e;
			busy = false;
			return;
		}
		// spremljeno je; nacrt postaje nova osnova
		try {
			const fresh = await api.service(service);
			head = fresh.head;
			initial = structuredClone($state.snapshot(draft));
			onsaved(fresh);
		} catch {
			// detalj će se osvježiti pri sljedećem učitavanju
		} finally {
			busy = false;
		}
	}

	/**
	 * Nakon 409: nova verzija iz gita postaje osnova; polja koja korisnik nije dirao uzimaju nove vrijednosti, a
	 * njegove izmjene ostaju (spremanje šalje razliku prema novoj osnovi).
	 */
	async function reloadAfterConflict() {
		busy = true;
		try {
			const [fresh, all] = await Promise.all([api.service(service), api.services()]);
			const cs = all.find((s) => s.name === service)?.containers ?? containers;
			const next = initialSettings(fresh, cs, baseDomain);
			draft = rebaseSettings($state.snapshot(draft) as SettingsDraft, $state.snapshot(initial) as SettingsDraft, next);
			initial = next;
			head = fresh.head;
			saveError = null;
			result = null;
			onsaved(fresh);
		} catch (e) {
			saveError = e;
		} finally {
			busy = false;
		}
	}

	const cpuLabel = (n: number) => t('servisPostavke.cpuOznaka', { n: String(Math.round(n * 100) / 100).replace('.', ',') });
</script>

<div class="gm">
	<div>
		<div class="field">
			<label for="set-domain">{t('servisPostavke.domena')}<small>{t('servisPostavke.domenaOpis')}</small></label>
			<div class="inl">
				<input id="set-domain" type="text" placeholder={t('servisPostavke.bezDomene')} bind:value={draft.subdomain} />
				{#if baseDomain}<span class="mu">.{baseDomain}</span>{/if}
			</div>
		</div>
		<div class="field">
			<label for="set-expose">{t('servisPostavke.izlozeni')}</label>
			<div class="inl">
				<select id="set-expose" bind:value={draft.container}>
					{#each containers as c (c.name)}
						<option value={c.name}>{c.name}</option>
					{/each}
				</select>
				<input
					class="port"
					type="number"
					min="1"
					max="65535"
					aria-label={t('servisPostavke.port')}
					bind:value={draft.port}
				/>
			</div>
		</div>
		{#if !portOk}<div class="note bad" role="alert">{t('servisPostavke.portNeispravan')}</div>{/if}
		{#each containers as c (c.name)}
			{#if draft.limits[c.name] && bounds[c.name]}
				<div class="field">
					<span class="flabel">{c.name}<small>{t('servisPostavke.limiti')}</small></span>
					<div class="g2 sliders">
						<Slider
							bind:value={draft.limits[c.name].cpus}
							min={bounds[c.name].cpus.min}
							max={bounds[c.name].cpus.max}
							step={bounds[c.name].cpus.step}
							label={cpuLabel(draft.limits[c.name].cpus)}
							ariaLabel={t('servisPostavke.cpuZa', { kontejner: c.name })}
						/>
						<Slider
							bind:value={draft.limits[c.name].memoryMb}
							min={bounds[c.name].memoryMb.min}
							max={bounds[c.name].memoryMb.max}
							step={bounds[c.name].memoryMb.step}
							label={t('servisPostavke.memorijaOznaka', { n: draft.limits[c.name].memoryMb })}
							ariaLabel={t('servisPostavke.memorijaZa', { kontejner: c.name })}
						/>
					</div>
				</div>
			{/if}
		{/each}
		<div class="btns actions">
			<Btn variant="primary" disabled={busy || !dirty || !portOk} onclick={onsave}
				>{busy ? t('servisPostavke.spremam') : t('servisPostavke.spremi')}</Btn
			>
		</div>
	</div>
	<div class="side">
		<div class="note info">{t('servisPostavke.opis')}</div>
		{#if node && known}
			<p class="mu small">
				{t('servisPostavke.raspon', {
					jezgre: node.hw?.cores ?? '',
					mem: node.hw?.memMb ?? node.memTotalMb ?? '',
					node: node.name
				})}
			</p>
		{:else}
			<p class="mu small">{t('servisPostavke.hwNepoznat', { node: detail.spec.node })}</p>
		{/if}
		<SaveFeedback {result} error={saveError} />
		{#if saveError instanceof ConflictError && !saveError.busy}
			<div><Btn onclick={reloadAfterConflict}>{t('servis.ucitajNovo')}</Btn></div>
		{/if}
	</div>
</div>

<Confirm
	open={confirmRoute}
	message={t('servisPostavke.porukaRuta', { ime: service })}
	confirmLabel={t('servisPostavke.porukaRutaDa')}
	onconfirm={save}
	oncancel={() => (confirmRoute = false)}
/>

<style>
	.inl {
		display: flex;
		align-items: center;
		gap: 8px;
	}

	.inl .port {
		width: 110px;
	}

	.flabel {
		font-weight: 500;
	}

	.flabel small {
		display: block;
		font-weight: 400;
		color: var(--mu);
		font-size: 12px;
	}

	.sliders {
		gap: 18px;
	}

	.actions {
		margin-top: 18px;
	}

	.side {
		display: grid;
		gap: 14px;
		align-content: start;
	}

	.small {
		font-size: 12.5px;
	}
</style>
