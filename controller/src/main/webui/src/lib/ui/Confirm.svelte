<script lang="ts">
	import { t } from '../i18n/t';
	import Btn from './Btn.svelte';
	import { portal } from './portal';

	/** Potvrda razorne radnje u vizualnom jeziku GUI-ja; prikazuje se samo dok je `open`. */
	interface Props {
		open: boolean;
		message: string;
		confirmLabel: string;
		onconfirm: () => void;
		oncancel: () => void;
	}

	let { open, message, confirmLabel, onconfirm, oncancel }: Props = $props();

	function onkeydown(e: KeyboardEvent) {
		if (open && e.key === 'Escape') oncancel();
	}
</script>

<svelte:window {onkeydown} />

{#if open}
	<div class="scrim" use:portal>
		<div class="sh box-wrap">
			<div class="box" role="alertdialog" aria-modal="true" aria-labelledby="confirm-msg">
				<p id="confirm-msg">{message}</p>
				<div class="btns">
					<Btn variant="danger" onclick={onconfirm}>{confirmLabel}</Btn>
					<Btn onclick={oncancel}>{t('potvrda.odustani')}</Btn>
				</div>
			</div>
		</div>
	</div>
{/if}

<style>
	.scrim {
		position: fixed;
		inset: 0;
		z-index: 50;
		background: rgb(27 35 45 / 0.35);
		display: grid;
		place-items: center;
		padding: 20px;
	}

	.box-wrap {
		max-width: 480px;
		width: 100%;
	}

	.box {
		border: 2px solid var(--ink);
		background: var(--white);
		padding: 22px 24px 20px;
	}

	p {
		font-size: 14px;
		line-height: 1.5;
		margin-bottom: 18px;
	}

	.btns {
		display: flex;
		gap: 12px;
		flex-wrap: wrap;
	}
</style>
