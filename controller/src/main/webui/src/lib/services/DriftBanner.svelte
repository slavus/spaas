<script lang="ts">
	import { canResolveDrift, viewingAs } from '#lib/access.ts';
	import { api, describe, ValidationError, type DriftKind } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { acceptedInfo, envMissingOnNode, secretKeys } from '#lib/history.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import { toast } from '#lib/toast.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * Drift servisa ili Caddyfilea na edgeu: razlika gita i noda s akcijama iz DriftResource. „Prihvati u git“ commita
	 * odabrane datoteke s noda (zadano sve; neodabrane ostaju iz gita), „Pregazi verzijom iz gita“ ponovno primjenjuje git.
	 */
	interface Props {
		/** servis, ili edge node za `kind = 'caddy'` */
		service: string;
		kind?: Extract<DriftKind, 'service' | 'caddy'>;
		diff: string;
		/** odjeljci diffa (compose.yml, app.yml, .env); prazno: bez izbora, prihvaća se sve */
		files?: string[];
		/** razlog zašto se drift ne može prihvatiti; null kad može */
		acceptBlocked?: string | null;
		/** datoteke koje se ne prihvaćaju (npr. privatni ključ na edgeu) → razlog; samo pregazi */
		blocked?: Record<string, string>;
		/** nakon uspješne akcije; roditelj ponovno učitava servis */
		onresolved: (message?: string) => void | Promise<void>;
	}

	let {
		service,
		kind = 'service',
		diff,
		files = [],
		acceptBlocked = null,
		blocked = {},
		onresolved
	}: Props = $props();

	/** prihvaćanje i pregazivanje: servis `svc.deploy`, Caddy `cluster.settings`; bez prava samo razlika */
	const allowed = $derived(canResolveDrift(session.me, { kind, subject: service }));
	const readOnly = $derived(viewingAs(session.me));

	/** tekstovi po vrsti: Caddy prihvaća samo ručni dio i conf datoteke, a pregazivanje ide na edge */
	const caddy = $derived(kind === 'caddy');
	const title = $derived(caddy ? t('driftBanner.caddyNaslov', { edge: service }) : t('driftBanner.naslov'));

	let busy = $state(false);
	let confirm = $state(false);
	let message = $state<string | null>(null);
	let error = $state<string | null>(null);
	/** datoteke koje se ne prihvaćaju (zadano: sve se prihvaćaju) */
	let skipped = $state<string[]>([]);

	const selected = $derived(files.filter((f) => !skipped.includes(f) && !blocked[f]));
	const secrets = $derived(secretKeys(diff));

	function toggle(file: string, on: boolean) {
		skipped = on ? skipped.filter((f) => f !== file) : [...skipped, file];
	}

	/** Caddy: noviji commit Caddyja još nije primijenjen; prihvaćanje stanja edgea ga poništava (izričita potvrda) */
	let confirmRevert = $state(false);

	async function run(action: () => Promise<string>) {
		busy = true;
		message = null;
		error = null;
		try {
			message = await action();
			// jedna povratna informacija: servis toast, Caddy poruka stranice (onresolved)
			if (!caddy) toast(message, service);
			skipped = [];
			await onresolved(message);
		} catch (e) {
			if (caddy && e instanceof ValidationError && e.violations.some((v) => v.code === 'CADDY_NOT_APPLIED')) {
				confirmRevert = true;
			} else {
				error = describe(e);
			}
		} finally {
			busy = false;
		}
	}

	/** prihvaćanje .env-a koji na nodeu nedostaje čeka izričitu potvrdu (briše vrijednosti iz gita) */
	let confirmMissingEnv = $state(false);
	const takesMissingEnv = $derived(
		envMissingOnNode(diff) && (files.length === 0 || selected.includes('.env'))
	);

	function accept() {
		if (takesMissingEnv) {
			confirmMissingEnv = true;
			return;
		}
		return doAccept(false);
	}

	const doAccept = (acceptMissingEnv: boolean, revertUnapplied = false) =>
		run(async () => {
			confirmMissingEnv = false;
			confirmRevert = false;
			// sve odabrano: prazan popis (kontroler tada uzima sve datoteke s noda)
			const chosen = selected.length === files.length ? [] : selected;
			const r = await api.acceptDrift(kind, service, {
				files: chosen,
				acceptMissingEnv,
				...(revertUnapplied ? { revertUnapplied: true } : {})
			});
			return caddy ? acceptedInfo(r) : t('driftBanner.prihvaceno', { commit: short(r.commit ?? '') });
		});

	function overwrite() {
		confirm = false;
		return run(async () => {
			const r = await api.overwriteDrift(kind, service);
			const done = caddy ? t('driftBanner.caddyPregazeno') : t('driftBanner.pregazeno');
			// Caddy: greška vatrozida edgea (L4 portovi) nakon primijenjenog Caddyfilea
			return caddy && r?.applyError ? `${done} ${r.applyError}` : done;
		});
	}
</script>

<div class="note bad drift" role="alert">
	<b>{title}</b>
	<p>{caddy ? t('driftBanner.caddyOpis') : t('driftBanner.opis')}</p>
	<Code {title} text={diff} diff />
	{#if acceptBlocked}
		<p class="err">{t('driftBanner.nijeMoguce', { razlog: acceptBlocked })}</p>
	{:else if files.length > 1}
		<fieldset class="files">
			<legend>{t('driftBanner.datoteke')}</legend>
			{#each files as f (f)}
				<label>
					<input
						type="checkbox"
						checked={!skipped.includes(f) && !blocked[f]}
						disabled={busy || !!blocked[f]}
						onchange={(e) => toggle(f, e.currentTarget.checked)}
					/>
					<code>{f}</code>
					{#if blocked[f]}<small class="mu">({blocked[f]})</small>{/if}
				</label>
			{/each}
		</fieldset>
		{#if selected.length === 0}<p class="mu">{t('driftBanner.nistaOdabrano')}</p>{/if}
	{/if}
	{#if secrets.length > 0}
		<p class="mu">{t('driftBanner.tajne', { kljucevi: secrets.join(', ') })}</p>
	{/if}
	{#if allowed}
		<div class="btns">
			<Btn
				variant="primary"
				disabled={busy || readOnly || !!acceptBlocked || (files.length > 0 && selected.length === 0)}
				onclick={accept}>{caddy ? t('driftBanner.caddyPrihvati') : t('driftBanner.prihvati')}</Btn
			>
			<Btn variant="danger" disabled={busy || readOnly} onclick={() => (confirm = true)}>{t('driftBanner.pregazi')}</Btn>
		</div>
	{/if}
	{#if error}<p class="err" role="alert">{error}</p>{/if}
</div>

<Confirm
	open={confirmMissingEnv}
	message={t('driftBanner.envNedostaje', { ime: service })}
	confirmLabel={t('driftBanner.envNedostajeDa')}
	onconfirm={() => doAccept(true)}
	oncancel={() => (confirmMissingEnv = false)}
/>

<Confirm
	open={confirmRevert}
	message={t('driftBanner.caddyPonisti', { edge: service })}
	confirmLabel={t('driftBanner.caddyPonistiDa')}
	onconfirm={() => doAccept(false, true)}
	oncancel={() => (confirmRevert = false)}
/>

<Confirm
	open={confirm}
	message={caddy ? t('driftBanner.caddyPregaziPotvrda', { edge: service }) : t('driftBanner.pregaziPotvrda', { ime: service })}
	confirmLabel={t('driftBanner.pregaziDa')}
	onconfirm={overwrite}
	oncancel={() => (confirm = false)}
/>

<style>
	.drift {
		margin-bottom: 18px;
		display: grid;
		gap: 10px;
	}

	.drift p {
		margin: 0;
	}

	.files {
		border: 0;
		padding: 0;
		margin: 0;
		display: flex;
		flex-wrap: wrap;
		gap: 6px 16px;
		align-items: center;
	}

	.files legend {
		float: inline-start;
		margin-inline-end: 4px;
		font-weight: 600;
	}

	.files label {
		display: inline-flex;
		gap: 6px;
		align-items: center;
	}
</style>
