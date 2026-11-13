<script lang="ts">
	import type { Snippet } from 'svelte';
	import { can, viewingAs } from '../access';
	import { t } from '../i18n/t';
	import { session } from '../session.svelte.ts';
	import Btn from '../ui/Btn.svelte';
	import Code from '../ui/Code.svelte';
	import Deny from '../ui/Deny.svelte';

	/**
	 * Kartica Compose: uređivanje compose.yml, poruka commita, „samo commitaj“ i app.yml samo za čitanje.
	 * Bez `svc.deploy` na servisu compose je samo za čitanje, a u načinu „prikaži kao“ spremanje je onemogućeno.
	 */
	interface Props {
		service: string;
		compose: string;
		message: string;
		commitOnly: boolean;
		dirty: boolean;
		busy: boolean;
		appYml?: string | null;
		onsave: () => void;
		feedback?: Snippet;
	}

	let {
		service,
		compose = $bindable(),
		message = $bindable(),
		commitOnly = $bindable(),
		dirty,
		busy,
		appYml,
		onsave,
		feedback
	}: Props = $props();

	const allowed = $derived(can(session.me, 'svc.deploy', service));
	const locked = $derived(!allowed || viewingAs(session.me));
</script>

<div class="gm">
	<Code title="services/{service}/compose.yml" meta={dirty ? t('servis.izmijenjeno') : t('servis.bezIzmjena')}>
		<textarea class="ed" dir="ltr" spellcheck="false" aria-label="compose.yml" readonly={locked} bind:value={compose}></textarea>
	</Code>
	<div class="side">
		<div class="note info">{t('servis.composeOpis')}</div>
		{#if allowed}
			<label class="lbl" for="cmsg">{t('servis.porukaCommita')}</label>
			<input id="cmsg" type="text" disabled={locked} bind:value={message} />
			<label class="chk">
				<input type="checkbox" disabled={locked} bind:checked={commitOnly} />
				{t('servis.samoCommitaj')}
			</label>
			{#if commitOnly}<p class="mu desc">{t('servis.samoCommitajOpis')}</p>{/if}
			<div class="btns">
				<Btn variant="primary" disabled={locked || busy || !message.trim()} onclick={onsave}
					>{busy ? t('servis.spremam') : commitOnly ? t('servis.spremiSamoCommit') : t('servis.spremi')}</Btn
				>
			</div>
			{@render feedback?.()}
		{:else}
			<Deny perm="svc.deploy" />
		{/if}
		{#if appYml}
			<div>
				<p class="mu desc">{t('servis.appYmlOpis')}</p>
				<Code title="services/{service}/app.yml" meta={t('preuzet.samoCitanje')}>
					<textarea class="ed ro" dir="ltr" spellcheck="false" readonly aria-label="app.yml" value={appYml}></textarea>
				</Code>
			</div>
		{/if}
	</div>
</div>

<style>
	.side {
		display: grid;
		gap: 14px;
		align-content: start;
	}

	.lbl {
		font-weight: 700;
		margin-bottom: -6px;
	}

	.chk {
		display: flex;
		gap: 8px;
		align-items: center;
		font-weight: 700;
	}

	.desc {
		font-size: 12.5px;
		margin-bottom: 10px;
	}

	textarea.ed {
		display: block;
		width: 100%;
		border: 0;
		min-height: 520px;
	}

	textarea.ro {
		min-height: 120px;
		background: transparent;
		color: var(--mu);
	}
</style>
