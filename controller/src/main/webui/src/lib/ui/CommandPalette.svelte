<script lang="ts">
	import { goto } from '$app/navigation';
	import { canAnyService } from '../access';
	import { api, type ServiceSummary } from '../api';
	import { t } from '../i18n/t';
	import { buildItems, filterItems, paletteShortcutBlocked, type PaletteItem } from '../palette';
	import { session } from '../session.svelte';
	import { focusTrap } from './focusTrap';
	import { portal } from './portal';

	/**
	 * Paleta naredbi (mockup `openPalette`, `palF`, `palK`): Ctrl+K ili Cmd+K bilo gdje je otvara, upis filtrira,
	 * strelice biraju, Enter otvara odabranu stavku, Escape i klik izvan zatvaraju. Nudi samo ono što korisnik
	 * smije vidjeti (`buildItems`). `open` se može vezati (gumb u zaglavlju).
	 */
	let { open = $bindable(false) }: { open?: boolean } = $props();

	let q = $state('');
	let active = $state(0);
	let services = $state<ServiceSummary[]>([]);

	const items = $derived(
		buildItems(session.me, session.status, services, session.status?.nodes ?? [])
	);
	const shown = $derived(filterItems(items, q));

	// svako otvaranje: prazan upit, prva stavka i svjež popis servisa (greška ostavlja samo stranice)
	$effect(() => {
		if (!open) return;
		q = '';
		active = 0;
		if (!canAnyService(session.me, 'svc.view')) return;
		let live = true;
		api.services().then(
			(list) => {
				if (live && Array.isArray(list)) services = list;
			},
			() => {}
		);
		return () => {
			live = false;
		};
	});

	const optionId = (i: number) => `pal-opt-${i}`;

	function close() {
		open = false;
	}

	function choose(item: PaletteItem | undefined) {
		if (!item) return;
		close();
		void goto(item.href);
	}

	function onwindowkey(e: KeyboardEvent) {
		if (
			(e.ctrlKey || e.metaKey) &&
			!e.altKey &&
			!e.shiftKey &&
			e.key.toLowerCase() === 'k' &&
			session.me &&
			// otvorena paleta je i sama aria-modal: prečac u njoj ostaje njen
			(open || !paletteShortcutBlocked(e.target, document))
		) {
			e.preventDefault();
			open = true;
		}
	}

	function onkey(e: KeyboardEvent) {
		if (e.key === 'ArrowDown') {
			e.preventDefault();
			active = Math.min(active + 1, shown.length - 1);
		} else if (e.key === 'ArrowUp') {
			e.preventDefault();
			active = Math.max(active - 1, 0);
		} else if (e.key === 'Enter') {
			e.preventDefault();
			choose(shown[active]);
		} else if (e.key === 'Escape') {
			e.preventDefault();
			e.stopPropagation();
			close();
		}
	}

	function oninput() {
		active = 0;
	}

	/** Odabrana stavka ostaje vidljiva na popisu koji se pomiče. */
	function reveal(node: HTMLElement, on: boolean) {
		const go = (v: boolean) => {
			if (v) node.scrollIntoView?.({ block: 'nearest' });
		};
		go(on);
		return { update: go };
	}
</script>

<svelte:window onkeydown={onwindowkey} />

{#if open}
	<!-- klik na zatamnjenu pozadinu zatvara; tipkovnicom zatvara Escape u polju za upis -->
	<!-- svelte-ignore a11y_click_events_have_key_events -->
	<div
		class="ov"
		role="presentation"
		use:portal
		onclick={(e) => {
			if (e.target === e.currentTarget) close();
		}}
	>
		<div class="sh">
			<div class="pal" role="dialog" aria-modal="true" aria-label={t('paleta.naslov')} use:focusTrap>
				<input
					type="text"
					data-autofocus
					role="combobox"
					aria-expanded="true"
					aria-controls="pal-list"
					aria-autocomplete="list"
					aria-activedescendant={shown.length ? optionId(active) : undefined}
					aria-label={t('paleta.naslov')}
					placeholder={t('paleta.upit')}
					autocomplete="off"
					spellcheck="false"
					bind:value={q}
					{oninput}
					onkeydown={onkey}
				/>
				<ul class="lst" id="pal-list" role="listbox" aria-label={t('paleta.naslov')}>
					{#each shown as item, i (item.href)}
						<!-- odabir mišem; tipkovnicom strelice i Enter u polju za upis (aria-activedescendant) -->
						<!-- svelte-ignore a11y_click_events_have_key_events -->
						<li
							id={optionId(i)}
							class="it"
							class:on={i === active}
							role="option"
							aria-selected={i === active}
							data-href={item.href}
							use:reveal={i === active}
							onclick={() => choose(item)}
							onpointermove={() => (active = i)}
						>
							<span>{item.label}</span><small
								>{t(`paleta.vrsta.${item.kind}`)}{#if item.hint}, <bdi>{item.hint}</bdi>{/if}</small
							>
						</li>
					{/each}
				</ul>
				{#if shown.length === 0}
					<p class="empty mu">{t('paleta.nista')}</p>
				{/if}
				<p class="help mu">{t('paleta.pomoc')}</p>
			</div>
		</div>
	</div>
{/if}

<style>
	.ov {
		position: fixed;
		inset: 0;
		background: rgb(27 35 45 / 0.45);
		display: grid;
		place-items: start center;
		padding: 9vh 16px 16px;
		z-index: 50;
	}

	.pal {
		background: var(--white);
		border: 2px solid var(--ink);
		width: min(560px, calc(100vw - 32px));
	}

	input {
		width: 100%;
		font: inherit;
		font-size: 15px;
		border: 0;
		border-block-end: 2px solid var(--ink);
		padding: 12px 16px;
		background: var(--white);
		color: var(--ink);
	}

	input:focus {
		outline: 2px solid var(--or);
		outline-offset: -4px;
	}

	.lst {
		list-style: none;
		margin: 0;
		max-height: 340px;
		overflow: auto;
		padding: 6px 0;
	}

	.lst:empty {
		display: none;
	}

	.it {
		display: flex;
		justify-content: space-between;
		gap: 14px;
		padding: 8px 16px;
		font-size: 13.5px;
		cursor: pointer;
	}

	.it.on {
		background: var(--ink);
		color: var(--white);
	}

	.it small {
		color: var(--mu);
		white-space: nowrap;
	}

	.it.on small {
		color: var(--soft);
	}

	.empty {
		padding: 12px 16px;
		font-size: 13px;
	}

	.help {
		border-block-start: 1px solid var(--soft);
		padding: 6px 16px;
		font-size: 11.5px;
	}
</style>
