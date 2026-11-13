<script lang="ts">
	import { canCluster, viewingAs } from '#lib/access.ts';
	import { session } from '#lib/session.svelte.ts';
	import { goto } from '$app/navigation';
	import { api, describe, type Drift } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * Drift noda (kartica Profil): odstupanja od profila i generirane datoteke backupa s kvačicama. „Prihvati odabrano
	 * u git“ upisuje stavke u driftAccepted (sigurnosne postavke i generirane datoteke su onemogućene, uz razlog);
	 * „Pregazi“ pokreće posao (ponovna primjena profila i instalacija backupa) i vodi na njega.
	 */
	interface Props {
		node: string;
		/** preuzeti server: pregazivanje ne primjenjuje profil (postupno ojačavanje) */
		adopted: boolean;
		/** nakon prihvaćanja; roditelj osvježava provjeru profila */
		onchanged?: () => void | Promise<void>;
	}

	let { node, adopted, onchanged }: Props = $props();

	let drift = $state<Drift | null>(null);
	let busy = $state(false);
	let confirm = $state(false);
	let message = $state<string | null>(null);
	let note = $state<string | null>(null);
	let error = $state<string | null>(null);
	/** odabrane stavke (zadano: sve koje se mogu prihvatiti) */
	let chosen = $state<string[]>([]);

	const blocked = $derived(drift?.blocked ?? {});
	const acceptable = $derived((drift?.files ?? []).filter((f) => !blocked[f]));
	/** samo generirane datoteke (apsolutne putanje): pregazivanje ne primjenjuje profil */
	const generatedOnly = $derived((drift?.files ?? []).length > 0 && (drift?.files ?? []).every((f) => f.startsWith('/')));
	const confirmText = $derived(
		generatedOnly
			? t('driftNoda.pregaziPotvrdaGenerirane', { node })
			: adopted
				? t('driftNoda.pregaziPotvrdaPreuzeti', { node })
				: t('driftNoda.pregaziPotvrda', { node })
	);

	async function load(n: string) {
		try {
			const all = await api.drift();
			drift = Array.isArray(all) ? (all.find((d) => d.kind === 'node' && d.subject === n) ?? null) : null;
		} catch {
			// popis drifta ne smije srušiti karticu
			drift = null;
		}
		chosen = acceptable.slice();
	}

	$effect(() => {
		load(node);
	});

	function toggle(item: string, on: boolean) {
		chosen = on ? [...chosen.filter((c) => c !== item), item] : chosen.filter((c) => c !== item);
	}

	async function accept() {
		busy = true;
		message = null;
		error = null;
		try {
			const r = await api.acceptDrift('node', node, { files: chosen });
			message = t('driftNoda.prihvaceno', { commit: short(r.commit) });
			toast(message, node);
			await load(node);
			await onchanged?.();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	async function overwrite() {
		confirm = false;
		busy = true;
		message = null;
		error = null;
		try {
			const r = await api.overwriteDrift('node', node);
			if (r?.jobId) {
				await goto(`/jobs/${encodeURIComponent(r.jobId)}`);
				return;
			}
			// bez posla (preuzeti server, samo stavke profila): napomena i svježi red
			await load(node);
			note = r?.note ?? null;
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	/** drift noda (prihvati u git, pregazi) traži cluster.settings; u „prikaži kao“ onemogućeno */
	const mayResolve = $derived(canCluster(session.me, 'cluster.settings'));
</script>

{#if drift}
	<div class="note bad nd" role="alert">
		<b>{t('driftNoda.naslov', { node })}</b>
		<p>{t('driftNoda.opis')}</p>
		<fieldset class="items">
			<legend>{t('driftNoda.stavke')}</legend>
			{#each drift.files as f (f)}
				<label class:off={!!blocked[f]}>
					<input
						type="checkbox"
						checked={!blocked[f] && chosen.includes(f)}
						disabled={busy || !!blocked[f]}
						onchange={(e) => toggle(f, e.currentTarget.checked)}
					/>
					<code>{f}</code>
					{#if blocked[f]}<small class="mu">({blocked[f]})</small>{/if}
				</label>
			{/each}
		</fieldset>
		<Code title={t('driftNoda.razlika')} text={drift.diff} diff />
		{#if drift.acceptBlocked}<p class="mu">{t('driftBanner.nijeMoguce', { razlog: drift.acceptBlocked })}</p>{/if}
		{#if mayResolve}
			<div class="btns">
				<Btn
					variant="primary"
					disabled={busy || viewingAs(session.me) || !!drift.acceptBlocked || acceptable.length === 0 || chosen.length === 0}
					onclick={accept}>{t('driftNoda.prihvati')}</Btn
				>
				<Btn variant="danger" disabled={busy || viewingAs(session.me)} onclick={() => (confirm = true)}
					>{t('driftNoda.pregazi')}</Btn
				>
			</div>
		{/if}
		{#if adopted}<p class="mu">{t('driftNoda.preuzetiNapomena')}</p>{/if}
		{#if message}<p class="ok" role="status">{message}</p>{/if}
		{#if note}
			<p class="mu" role="status">
				{note} <a class="u" href="/nodes/{encodeURIComponent(node)}?tab=hardening">{t('driftNoda.ojacavanje')}</a>
			</p>
		{/if}
		{#if error}<p class="err" role="alert">{error}</p>{/if}
	</div>
{/if}

<Confirm
	open={confirm}
	message={confirmText}
	confirmLabel={t('driftNoda.pregaziDa')}
	onconfirm={overwrite}
	oncancel={() => (confirm = false)}
/>

<style>
	.nd {
		margin-bottom: 14px;
		display: grid;
		gap: 10px;
	}

	.nd p {
		margin: 0;
	}

	.items {
		border: 0;
		padding: 0;
		margin: 0;
		display: grid;
		gap: 4px;
	}

	.items legend {
		font-weight: 600;
		margin-bottom: 4px;
	}

	.items label {
		display: inline-flex;
		gap: 6px;
		align-items: center;
		font-size: 12.5px;
	}

	.items label.off {
		color: var(--mu);
	}
</style>
