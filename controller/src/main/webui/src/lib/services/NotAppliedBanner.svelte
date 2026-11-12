<script lang="ts">
	import { can, viewingAs } from '#lib/access.ts';
	import { api, describe } from '#lib/api.ts';
	import { short } from '#lib/format.ts';
	import { t } from '#lib/i18n/t.ts';
	import { session } from '#lib/session.svelte.ts';
	import Btn from '#lib/ui/Btn.svelte';
	import Code from '#lib/ui/Code.svelte';
	import Confirm from '#lib/ui/Confirm.svelte';

	/**
	 * „Samo commitaj“: commit je u gitu, a na nodeu nije primijenjen. Razlika prema nodeu je očekivana, pa glavna
	 * akcija primjenjuje git (overwrite); prihvaćanje stanja noda poništilo bi commit i traži potvrdu.
	 */
	interface Props {
		service: string;
		commit: string;
		/** razlika gita i noda, kad je detektor već vidi */
		diff: string | null;
		onresolved: () => void | Promise<void>;
	}

	let { service, commit, diff, onresolved }: Props = $props();

	/** primjena i vraćanje traže `svc.deploy` na servisu; u „prikaži kao“ onemogućeni */
	const allowed = $derived(can(session.me, 'svc.deploy', service));
	const readOnly = $derived(viewingAs(session.me));

	let busy = $state(false);
	let confirm = $state(false);
	let message = $state<string | null>(null);
	let error = $state<string | null>(null);

	async function run(action: () => Promise<string>) {
		busy = true;
		message = null;
		error = null;
		try {
			message = await action();
			await onresolved();
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	const applyGit = () =>
		run(async () => {
			const r = await api.overwriteDrift('service', service);
			return r?.applyError
				? t('nijePrimijenjen.primijenjenoCaddyCeka', { greska: r.applyError })
				: t('nijePrimijenjen.primijenjeno');
		});

	function revert() {
		confirm = false;
		return run(async () =>
			t('nijePrimijenjen.vraceno', { commit: short((await api.acceptDrift('service', service, { revertUnapplied: true })).commit) })
		);
	}
</script>

<div class="note na" role="status">
	<b>{t('nijePrimijenjen.naslov', { commit: short(commit) })}</b>
	<p>{t('nijePrimijenjen.opis')}</p>
	{#if diff}<Code title={t('nijePrimijenjen.razlika')} text={diff} diff />{/if}
	{#if allowed}
		<div class="btns">
			<Btn variant="primary" disabled={busy || readOnly} onclick={applyGit}>{t('nijePrimijenjen.primijeni')}</Btn>
			<Btn variant="danger" disabled={busy || readOnly} onclick={() => (confirm = true)}>{t('nijePrimijenjen.vrati')}</Btn>
		</div>
	{/if}
	{#if message}<p class="ok">{message}</p>{/if}
	{#if error}<p class="err" role="alert">{error}</p>{/if}
</div>

<Confirm
	open={confirm}
	message={t('nijePrimijenjen.vratiPotvrda', { commit: short(commit), ime: service })}
	confirmLabel={t('nijePrimijenjen.vratiDa')}
	onconfirm={revert}
	oncancel={() => (confirm = false)}
/>

<style>
	.na {
		margin-bottom: 18px;
		display: grid;
		gap: 10px;
	}

	.na p {
		margin: 0;
	}
</style>
