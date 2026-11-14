<script lang="ts">
	import { profileDescription } from '../builtinText.ts';
	import { canCluster, viewingAs } from '../access';
	import { session } from '../session.svelte.ts';
	import { goto } from '$app/navigation';
	import { api, describe, type NodeSummary, type ProfileInfo, type ProfileStatus } from '../api';
	import { short, when } from '../format';
	import { t } from '../i18n/t';
	import Btn from '../ui/Btn.svelte';
	import Confirm from '../ui/Confirm.svelte';
	import { AUTO_PROFILES, profileBody } from './nodes';
	import NodeDriftPanel from './NodeDriftPanel.svelte';
	import ProfileOrder from './ProfileOrder.svelte';

	/**
	 * Profil noda: stanje zadnje provjere (odstupanje), profili noda (base i edge zaključani), dodatni paketi i hook.
	 * Spremanje je commit (PUT …/profiles); suha proba i primjena su poslovi, primjena uz potvrdu.
	 */
	interface Props {
		node: NodeSummary;
		onsaved?: () => void;
	}

	let { node, onsaved }: Props = $props();

	let profiles = $state<ProfileInfo[]>([]);
	let status = $state<ProfileStatus | null>(null);
	let loadError = $state<string | null>(null);
	// svjesno početne vrijednosti iz noda: dalje ih mijenja korisnik
	// svelte-ignore state_referenced_locally
	let selected = $state<string[]>((node.profiles ?? []).filter((p) => !AUTO_PROFILES.includes(p)));
	// svelte-ignore state_referenced_locally
	let extra = $state((node.extraPackages ?? []).join(', '));
	// svelte-ignore state_referenced_locally
	let hook = $state(node.hook ?? '');
	let busy = $state(false);
	let msg = $state<string | null>(null);
	let error = $state<string | null>(null);
	let confirmApply = $state(false);

	// "bootstrap" je sažetak skripte (čeka primjenu), ne razlika
	const drift = $derived((status?.items ?? []).filter((i) => !i.skipped && i.step !== 'bootstrap'));

	$effect(() => {
		const name = node.name;
		Promise.all([api.profiles(), api.nodeProfile(name)]).then(
			([p, s]) => {
				profiles = p;
				status = s;
			},
			(e) => (loadError = describe(e))
		);
	});

	function checked(p: string): boolean {
		return p === 'base' || (p === 'edge' && node.edge) || selected.includes(p);
	}

	/** novi profil ide na kraj (nadjačava ranije); redoslijed se mijenja strelicama */
	function toggle(p: string, on: boolean) {
		selected = on ? [...selected.filter((x) => x !== p), p] : selected.filter((x) => x !== p);
	}

	async function save() {
		busy = true;
		msg = null;
		error = null;
		try {
			const r = await api.setNodeProfiles(node.name, profileBody(selected, extra, hook));
			msg = t('profil.spremljeno', { commit: short(r.commit) });
			onsaved?.();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function job(kind: 'check' | 'apply') {
		confirmApply = false;
		busy = true;
		error = null;
		try {
			const r = kind === 'check' ? await api.profileCheck(node.name) : await api.profileApply(node.name);
			await goto(`/jobs/${r.jobId}`);
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	/** profili noda i primjena: cluster.settings; suha proba: node.manage; u „prikaži kao“ samo pregled */
	const editProfiles = $derived(canCluster(session.me, 'cluster.settings'));
	const mayCheck = $derived(canCluster(session.me, 'node.manage'));
	const ro = $derived(viewingAs(session.me));
</script>

{#if loadError}<div class="note bad" role="alert">{loadError}</div>{/if}

<div class="gm">
	<div>
		<NodeDriftPanel
			node={node.name}
			adopted={node.origin !== 'spaas'}
			onchanged={async () => {
				status = await api.nodeProfile(node.name);
			}}
		/>
		{#if status}
			{#if status.state === 'drift'}
				<div class="note state">
					<b>{t('profil.odstupa')}</b>
					<ul>
						{#each drift as i, k (k)}
							<li class:acc={i.accepted}>
								{t('profil.stavka', { step: i.step, item: i.item, want: i.want ?? '—', have: i.have ?? '—' })}
								{#if i.accepted}<span class="mu">({t('profil.prihvaceno')})</span>{/if}
							</li>
						{/each}
					</ul>
				</div>
			{:else if status.state === 'script-pending'}
				<div class="note state">{t('profil.skriptaCeka')}</div>
			{:else if status.state === 'unknown' && status.error}
				<div class="note bad state">{t('profil.provjeraNije', { poruka: status.error })}</div>
			{:else if status.state === 'in-sync'}
				<p class="ok-line state">{t('profil.uSkladu')}</p>
			{:else}
				<p class="mu state">{t('profil.nijeProvjereno')}</p>
			{/if}
			{#if status.checkedAt}<p class="mu small">{t('profil.provjereno', { kada: when(status.checkedAt) })}</p>{/if}
		{/if}

		<fieldset class="bare" disabled={!editProfiles || ro} data-testid="profile-form">
		<h3 class="s">{t('profil.profiliNaNodeu')} <span class="mu">{t('profil.profiliPod')}</span></h3>
		{#each profiles as p (p.name)}
			<div class="chk" class:locked={AUTO_PROFILES.includes(p.name)}>
				<input
					id="np-p-{p.name}"
					type="checkbox"
					checked={checked(p.name)}
					disabled={AUTO_PROFILES.includes(p.name)}
					onchange={(e) => toggle(p.name, e.currentTarget.checked)}
				/>
				<label for="np-p-{p.name}"><b>{p.name}</b> <span class="mu">{profileDescription(p.name, p.description)}</span></label>
				<a class="u ed" href="/settings/profiles?p={p.name}">{t('profil.uredi')}</a>
			</div>
		{/each}
		<ProfileOrder {selected} edge={node.edge} onchange={(l) => (selected = l)} />
		<div class="field top">
			<label for="np-extra">{t('noviNode.dodatniPaketi')}<small>{t('noviNode.dodatniPaketiOpis')}</small></label>
			<input id="np-extra" type="text" spellcheck="false" placeholder={t('noviNode.dodatniPaketiPrimjer')} bind:value={extra} />
		</div>
		<div class="field">
			<label for="np-hook">{t('noviNode.hook')}<small>{t('noviNode.hookOpis')}</small></label>
			<input id="np-hook" type="text" spellcheck="false" placeholder={t('noviNode.hookPrimjer')} bind:value={hook} />
		</div>
		</fieldset>
		{#if msg}<p class="ok-t small" role="status">{msg}</p>{/if}
		{#if error}<div class="note bad" role="alert">{error}</div>{/if}
		<div class="btns acts">
			{#if editProfiles}<Btn variant="dark" disabled={busy || ro} onclick={save}>{t('profil.spremi')}</Btn>{/if}
			{#if mayCheck}<Btn disabled={busy || ro} onclick={() => job('check')}>{t('profil.suhaProba')}</Btn>{/if}
			{#if editProfiles}
				<Btn variant="primary" disabled={busy || ro} onclick={() => (confirmApply = true)}>{t('profil.primijeni')}</Btn>
			{/if}
		</div>
	</div>
	<div class="note info">{t('profil.info', { node: node.name })}</div>
</div>

<Confirm
	open={confirmApply}
	message={t('profil.potvrdaPrimjene', { node: node.name })}
	confirmLabel={t('profil.potvrdaPrimjeneDa')}
	onconfirm={() => job('apply')}
	oncancel={() => (confirmApply = false)}
/>

<style>
	fieldset.bare {
		border: 0;
		margin: 0;
		padding: 0;
		min-width: 0;
	}

	.state {
		margin-bottom: 6px;
	}

	.note ul {
		font-size: 12.5px;
	}

	li.acc {
		color: var(--mu);
	}

	.ok-line {
		font-size: 13px;
		border-inline-start: 3px solid var(--ok);
		padding: 4px 10px;
		background: #eef8f3;
	}

	.small {
		font-size: 12px;
		margin-bottom: 16px;
	}

	h3.s {
		font-size: 13.5px;
		margin: 10px 0 8px;
	}

	h3.s .mu {
		font-weight: 400;
	}

	.chk {
		display: grid;
		grid-template-columns: 22px 1fr auto;
		gap: 8px;
		align-items: center;
		padding: 8px 0;
		border-bottom: 1px dashed var(--soft);
		font-size: 13px;
		cursor: pointer;
	}

	.chk input {
		width: 16px;
		height: 16px;
		accent-color: var(--ink);
	}

	.chk b {
		font-weight: 500;
	}

	.chk label {
		cursor: pointer;
	}

	.chk.locked label {
		cursor: default;
	}

	.ed {
		font-size: 12px;
	}

	.top {
		margin-top: 16px;
	}

	.acts {
		margin-top: 16px;
	}
</style>
