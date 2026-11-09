<script lang="ts">
	import { t } from '../i18n/t';
	import { moveProfile } from './nodes';

	/**
	 * Redoslijed spajanja profila: base (i edge na edge nodeu) uvijek prvi, zatim odabrani profili redom; kasniji
	 * nadjačava ranije vrijednosti istog ključa.
	 */
	interface Props {
		/** odabrani profili bez base i edge, redom */
		selected: string[];
		edge?: boolean;
		onchange: (list: string[]) => void;
	}

	let { selected, edge = false, onchange }: Props = $props();
	const fixed = $derived(edge ? ['base', 'edge'] : ['base']);
</script>

<div class="order">
	<h4>{t('profil.redoslijed')} <span class="mu">{t('profil.kasnijiNadjacava')}</span></h4>
	<ol>
		{#each fixed as p (p)}
			<li class="fixed"><span class="n">{fixed.indexOf(p) + 1}.</span><b>{p}</b><span class="mu tag">{t('profil.uvijekPrvi')}</span></li>
		{/each}
		{#each selected as p, i (p)}
			<li>
				<span class="n">{fixed.length + i + 1}.</span><b>{p}</b>
				<span class="mv">
					<button type="button" aria-label={t('profil.gore', { p })} disabled={i === 0} onclick={() => onchange(moveProfile(selected, p, -1))}
						>↑</button
					>
					<button
						type="button"
						aria-label={t('profil.dolje', { p })}
						disabled={i === selected.length - 1}
						onclick={() => onchange(moveProfile(selected, p, 1))}>↓</button
					>
				</span>
			</li>
		{/each}
	</ol>
</div>

<style>
	.order {
		margin-top: 14px;
		font-size: 12.5px;
	}

	h4 {
		font-size: 12.5px;
		margin-bottom: 6px;
	}

	h4 .mu {
		font-weight: 400;
	}

	ol {
		list-style: none;
		border: 1.5px solid var(--soft);
		background: #fff;
	}

	li {
		display: grid;
		grid-template-columns: 26px 1fr auto;
		align-items: center;
		padding: 4px 10px;
		border-bottom: 1px dashed var(--soft);
	}

	li:last-child {
		border-bottom: 0;
	}

	li b {
		font-weight: 500;
	}

	.fixed {
		color: var(--mu);
	}

	.n {
		color: var(--or2);
		font-weight: 700;
	}

	.tag {
		font-size: 11.5px;
	}

	.mv {
		display: flex;
		gap: 4px;
	}

	.mv button {
		border: 1.5px solid var(--ink);
		background: var(--white);
		width: 24px;
		height: 22px;
		cursor: pointer;
		font: inherit;
		line-height: 1;
	}

	.mv button:disabled {
		opacity: 0.3;
		cursor: default;
	}
</style>
