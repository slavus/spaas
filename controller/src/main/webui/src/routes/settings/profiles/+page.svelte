<script lang="ts">
	import { profileDescription } from '#lib/builtinText.ts';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { api, ApiError, describe, ValidationError, type ProfileInfo } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Chip from '#lib/ui/Chip.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * Postavke → Profili: popis profila (ugrađeni i iz repoa) i YAML uređivač. Spremanje je strogo provjereno na
	 * kontroleru (422 s popisom grešaka) i iscrtava skripte nodeova koji koriste profil; na nodeovima se ništa ne mijenja.
	 */
	const NAME = /^[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?$/;

	let profiles = $state<ProfileInfo[]>([]);
	let current = $state(page.url.searchParams.get('p') ?? 'base');
	let yaml = $state('');
	let original = $state<string | null>(null);
	let loading = $state(false);
	let error = $state<string | null>(null);
	let violations = $state<string[]>([]);
	let msg = $state<string | null>(null);
	let busy = $state(false);
	let newName = $state('');
	let confirmDelete = $state(false);

	const info = $derived(profiles.find((p) => p.name === current) ?? null);
	/** početni YAML novog profila (još ga nema ni u repou ni ugrađenog) */
	const TEMPLATE = 'description: \npackages:\n  common: []\n';
	const dirty = $derived(yaml !== (original ?? TEMPLATE));

	$effect(() => {
		loadList();
	});

	$effect(() => {
		loadYaml(current);
	});

	async function loadList() {
		try {
			profiles = await api.profiles();
		} catch (e) {
			error = describe(e);
		}
	}

	async function loadYaml(name: string) {
		loading = true;
		msg = null;
		violations = [];
		error = null;
		try {
			original = await api.profileYaml(name);
			yaml = original;
		} catch (e) {
			original = null;
			if (e instanceof ApiError && e.status === 404) {
				// novi profil: još ne postoji ni u repou ni ugrađen
				yaml = TEMPLATE;
			} else {
				original = '';
				yaml = '';
				error = describe(e);
			}
		} finally {
			loading = false;
		}
	}

	/** profil koji čeka potvrdu odbacivanja nespremljenih promjena trenutnog */
	let pending = $state<string | null>(null);

	function select(n: string) {
		if (n === current) return;
		if (dirty && !loading) pending = n;
		else current = n;
	}

	function openNew() {
		const n = newName.trim();
		if (!NAME.test(n)) return;
		newName = '';
		select(n);
	}

	async function save() {
		busy = true;
		msg = null;
		error = null;
		violations = [];
		try {
			const r = await api.putProfile(current, yaml);
			original = yaml;
			toast(t('profili.spremljeno', { commit: short(r.commit) }));
			await loadList();
		} catch (e) {
			if (e instanceof ValidationError) {
				violations = e.violations.length > 0 ? e.violations.map((v) => v.message) : [e.message];
			} else {
				error = describe(e);
			}
		} finally {
			busy = false;
		}
	}

	async function remove() {
		confirmDelete = false;
		busy = true;
		error = null;
		try {
			const r = await api.deleteProfile(current);
			toast(t('profili.spremljeno', { commit: short(r.commit) }));
			await loadList();
			await loadYaml(current);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function checkAll() {
		error = null;
		try {
			const r = await api.checkAllProfiles();
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		}
	}
</script>

<div class="gm side">
	<div>
		<ul class="plist">
			{#each profiles as p (p.name)}
				<li>
					<button type="button" class:on={p.name === current} onclick={() => select(p.name)}>
						<span class="arrow">{p.name === current ? '▸' : ''}</span>
						<span>
							<b>{p.name}</b>
							<small class="mu">{profileDescription(p.name, p.description)}</small>
						</span>
						<span class="cnt mu" title={p.usedBy.join(', ')}>{p.usedBy.length}</span>
					</button>
				</li>
			{/each}
			{#if !info && current}
				<li><button type="button" class="on"><span class="arrow">▸</span><span><b>{current}</b></span><span></span></button></li>
			{/if}
		</ul>
		<div class="newp">
			<label for="pf-new" class="mu">{t('profili.imeNovog')}</label>
			<div class="inl">
				<input id="pf-new" type="text" spellcheck="false" placeholder={t('profili.novi')} bind:value={newName} />
				<button type="button" class="go" disabled={!NAME.test(newName.trim())} onclick={openNew}>{t('profili.otvori')}</button>
			</div>
			{#if newName.trim() && !NAME.test(newName.trim())}<p class="err">{t('profili.neispravnoIme')}</p>{/if}
		</div>
		<p class="note info small">{t('profili.opis')}</p>
	</div>

	<div>
		<div class="code">
			<div class="fh">
				<span>profiles/{current}.yml</span>
				<span class="tags">
					{#if current === 'base'}<Chip variant="primary">{t('profili.obavezan')}</Chip>{/if}
					{#if info?.builtin}<Chip variant="ghost">{t('profili.ugraden')}</Chip>{/if}
					{#if info?.inRepo}<Chip variant="ghost">{t('profili.uRepou')}</Chip>{/if}
					{#if info}<span>{t('profili.naNodeova', { n: info.usedBy.length })}</span>{/if}
				</span>
			</div>
			<textarea
				class="ed"
				spellcheck="false"
				aria-label="profiles/{current}.yml"
				disabled={loading}
				bind:value={yaml}
			></textarea>
		</div>
		{#if violations.length > 0}
			<div class="note bad msg" role="alert">
				<b>{t('profili.greske')}</b>
				<ul>{#each violations as v, i (i)}<li>{v}</li>{/each}</ul>
			</div>
		{/if}
		{#if error}<div class="note bad msg" role="alert">{error}</div>{/if}
		{#if msg}<p class="ok-t small msg" role="status">{msg}</p>{/if}
		<div class="btns acts">
			<Btn variant="primary" disabled={busy || !dirty} onclick={save}>{busy ? t('profili.spremam') : t('profili.spremi')}</Btn>
			{#if info?.inRepo && current !== 'base'}
				<Btn variant="danger" disabled={busy} onclick={() => (confirmDelete = true)}
					>{info.builtin ? t('profili.vratiUgradeni') : t('profili.obrisi')}</Btn
				>
			{/if}
			<span class="sp"></span>
			<Btn onclick={checkAll}>{t('profili.suhaProba')}</Btn>
		</div>
		<p class="mu small right">{t('profili.suhaProbaOpis')}</p>
	</div>
</div>

<Confirm
	open={pending !== null}
	message={t('profili.potvrdaOdbacivanja', { ime: current, novi: pending ?? '' })}
	confirmLabel={t('profili.potvrdaOdbacivanjaDa')}
	onconfirm={() => {
		current = pending ?? current;
		pending = null;
	}}
	oncancel={() => (pending = null)}
/>
<Confirm
	open={confirmDelete}
	message={t('profili.potvrdaBrisanja', { ime: current })}
	confirmLabel={t('profili.potvrdaBrisanjaDa')}
	onconfirm={remove}
	oncancel={() => (confirmDelete = false)}
/>

<style>
	.side {
		grid-template-columns: 300px 1fr;
	}

	.plist {
		list-style: none;
		border-top: 2px solid var(--ink);
	}

	.plist button {
		width: 100%;
		display: grid;
		grid-template-columns: 16px 1fr auto;
		gap: 6px;
		align-items: start;
		text-align: start;
		background: none;
		border: 0;
		border-bottom: 1px dashed var(--soft);
		padding: 9px 4px;
		cursor: pointer;
		font-size: 13px;
	}

	.plist button:hover {
		background: #fff;
	}

	.plist button.on b {
		font-weight: 700;
	}

	.plist b {
		font-weight: 500;
		display: block;
	}

	.plist small {
		font-size: 11.5px;
		line-height: 1.35;
		display: block;
	}

	.arrow {
		color: var(--or);
	}

	.cnt {
		font-size: 12px;
	}

	.newp {
		margin: 16px 0 18px;
		display: grid;
		gap: 5px;
		font-size: 12px;
	}

	.go {
		border: 2px solid var(--ink);
		border-inline-start: 0;
		background: var(--ink);
		color: #fff;
		padding: 0 12px;
		cursor: pointer;
		font-weight: 700;
	}

	.go:disabled {
		opacity: 0.4;
		cursor: default;
	}

	.small {
		font-size: 12px;
	}

	.code {
		background: var(--scr);
		border: 2px solid var(--ink);
	}

	.fh {
		padding: 8px 14px;
		border-bottom: 1px solid var(--scr2);
		color: var(--scrmu);
		display: flex;
		justify-content: space-between;
		gap: 12px;
		font-size: 12.5px;
	}

	.tags {
		display: flex;
		gap: 8px;
		align-items: center;
	}

	textarea.ed {
		border: 0;
		width: 100%;
		min-height: 520px;
		display: block;
	}

	.msg {
		margin-top: 12px;
	}

	.acts {
		margin-top: 14px;
		align-items: center;
	}

	.sp {
		flex: 1;
	}

	.right {
		text-align: end;
		margin-top: 6px;
	}
</style>
