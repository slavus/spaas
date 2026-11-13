<script lang="ts">
	import { tick } from 'svelte';
	import { goto } from '$app/navigation';
	import { api, describe } from './api';
	import { t } from './i18n/t';
	import { level, matches, openStream, Ring, stripAnsi, type LogEvent, type OpenFailure } from './logs';
	import Btn from './ui/Btn.svelte';

	/**
	 * Logovi servisa (mockup `svcLogs`). Uz „prati“ tok uživo (SSE, zadnjih 200 redaka pa novi), inače dosadašnji
	 * `GET …/logs` s osvježavanjem na zahtjev. Retci su samo tekst (bez HTML-a, ANSI uklonjen). Tok se zatvara pri
	 * promjeni kontejnera, servisa ili kartice; filter mijenja samo prikaz.
	 */
	interface Props {
		service: string;
		/** compose kontejneri servisa (izbor „svi kontejneri“ i popis) */
		containers?: string[];
		/** node i compose.yml za redak „isto kao: ssh …“ */
		node?: string | null;
		composePath?: string | null;
	}

	let { service, containers = [], node = null, composePath = null }: Props = $props();

	const TAILS = [100, 200, 500, 1000];
	const FOLLOW_TAIL = 200;

	interface Line {
		id: number;
		kind: 'line' | 'gap';
		ts: string;
		c: string;
		text: string;
		lv: 'e' | 'w' | 'i';
		dropped: number;
	}

	let follow = $state(true);
	let container = $state('');
	let query = $state('');
	let tail = $state(200);
	let lines = $state<Line[]>([]);
	let busy = $state(false);
	let error = $state<string | null>(null);
	/** kraj toka ili neuspjelo otvaranje: poruka i smije li se nastaviti */
	let ended = $state<{ message: string; resume: boolean } | null>(null);
	/** povećanje ponovno otvara tok („nastavi“) */
	let epoch = $state(0);
	let boxEl = $state<HTMLDivElement | null>(null);
	let atBottom = true;

	const ring = new Ring<Line>(2000);
	let seq = 0;
	let flushTimer: ReturnType<typeof setTimeout> | null = null;
	/** filter koji ide kontroleru (`q`): postavlja se nakon 600 ms bez tipkanja ili na Enter */
	let serverQ = $state('');
	let qTimer: ReturnType<typeof setTimeout> | null = null;
	/** zatvaranje trenutnog toka (za skrivenu karticu) */
	let closeStream: (() => void) | null = null;
	const Q_DELAY = 600;
	/** skrivena kartica dulje od ovoga zatvara tok (ne drži mjesto ni udaljeni proces) */
	const HIDDEN_CLOSE_MS = 5 * 60_000;

	const shown = $derived(
		query ? lines.filter((l) => l.kind === 'gap' || matches(`${l.c} ${l.text}`, query)) : lines
	);
	const sameAs = $derived(
		`ssh ${node ?? '<node>'} docker compose -f ${composePath ?? `…/${service}/compose.yml`} logs -f${container ? ` ${container}` : ''}`
	);

	function add(l: Omit<Line, 'id'>) {
		ring.push({ ...l, id: ++seq });
		if (flushTimer) return;
		// prikaz se osvježava najviše svakih 50 ms, ne za svaki redak
		flushTimer = setTimeout(() => {
			flushTimer = null;
			lines = ring.items();
		}, 50);
	}

	function onevent(e: LogEvent) {
		if (e.type === 'line') {
			const text = stripAnsi(e.text ?? '');
			add({ kind: 'line', ts: e.ts ?? '', c: stripAnsi(e.c ?? ''), text, lv: level(text), dropped: 0 });
		} else if (e.type === 'gap') {
			add({ kind: 'gap', ts: '', c: '', text: '', lv: 'i', dropped: e.dropped ?? 0 });
		} else if (e.type === 'end') {
			const reason = e.reason ?? 'exited';
			const known = ['forbidden', 'timeout', 'limit', 'node-unavailable', 'exited'].includes(reason);
			ended = {
				message: t(`logovi.kraj.${known ? reason : 'exited'}`),
				resume: reason !== 'forbidden'
			};
		}
	}

	function onfail(f: OpenFailure) {
		if (f.status === 401) {
			void goto('/login');
			return;
		}
		ended = {
			message:
				f.status === 429
					? t('logovi.previse')
					: f.status === 403
						? t('logovi.kraj.forbidden')
						: t('greska.opcenito', { poruka: f.message ?? String(f.status) }),
			resume: f.status !== 403
		};
	}

	$effect(() => {
		if (!follow) return;
		const q = serverQ ? `&q=${encodeURIComponent(serverQ)}` : '';
		const url = `/api/services/${encodeURIComponent(service)}/logs/stream?container=${encodeURIComponent(container)}&tail=${FOLLOW_TAIL}${q}`;
		void epoch;
		ring.clear();
		lines = [];
		ended = null;
		error = null;
		atBottom = true;
		const close = openStream(url, {
			onevent,
			onfail,
			ondrop: () => (ended = { message: t('logovi.prekinuto'), resume: true })
		});
		closeStream = close;
		return () => {
			closeStream = null;
			close();
		};
	});

	// filter kontroleru (manje prometa i granica brzine broji samo tražene retke); lokalni filter odmah
	$effect(() => {
		const q = query;
		if (qTimer) clearTimeout(qTimer);
		qTimer = setTimeout(() => {
			qTimer = null;
			// i bez „prati“: kad se praćenje uključi, kontroler dobiva upravo ono što je u polju
			serverQ = q;
		}, Q_DELAY);
		return () => {
			if (qTimer) clearTimeout(qTimer);
		};
	});

	function onQueryKey(e: KeyboardEvent) {
		if (e.key !== 'Enter') return;
		if (qTimer) clearTimeout(qTimer);
		qTimer = null;
		serverQ = query;
	}

	// skrivena kartica: nakon 5 min tok se zatvara, „nastavi“ ga otvara ponovno
	$effect(() => {
		let hiddenTimer: ReturnType<typeof setTimeout> | null = null;
		const onVis = () => {
			if (hiddenTimer) clearTimeout(hiddenTimer);
			hiddenTimer = null;
			if (!document.hidden) return;
			hiddenTimer = setTimeout(() => {
				if (!closeStream) return;
				closeStream();
				closeStream = null;
				ended = { message: t('logovi.skriveno'), resume: true };
			}, HIDDEN_CLOSE_MS);
		};
		document.addEventListener('visibilitychange', onVis);
		return () => {
			document.removeEventListener('visibilitychange', onVis);
			if (hiddenTimer) clearTimeout(hiddenTimer);
		};
	});

	// zakazano osvježavanje prikaza ne smije pisati u uništenu komponentu
	$effect(() => () => {
		if (flushTimer) clearTimeout(flushTimer);
		flushTimer = null;
	});

	/**
	 * Redak `docker compose logs` pripada kontejneru: prefiks je `<kontejner>-<broj>` (npr. `app-1`), kod starijih
	 * verzija i `<projekt>-<kontejner>-<broj>`; točno ime vrijedi za `container_name`.
	 */
	function ofContainer(name: string, c: string): boolean {
		if (!c || !name) return true;
		if (name === c) return true;
		const esc = c.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
		return new RegExp(`(^|-)${esc}-\\d+$`).test(name);
	}

	$effect(() => {
		if (follow) return;
		void load(service, tail, container);
	});

	async function load(svc: string, n: number, c: string) {
		busy = true;
		error = null;
		ended = null;
		try {
			const text = (await api.logs(svc, n)).text ?? '';
			ring.clear();
			for (const raw of text.split('\n')) {
				if (!raw) continue;
				const clean = stripAnsi(raw);
				// docker compose logs: „kontejner  | redak“
				const m = /^(\S+)\s+\|\s?(.*)$/.exec(clean);
				const name = m ? m[1] : '';
				if (!ofContainer(name, c)) continue;
				const body = m ? m[2] : clean;
				ring.push({ id: ++seq, kind: 'line', ts: '', c: name, text: body, lv: level(body), dropped: 0 });
			}
			lines = ring.items();
			atBottom = true;
		} catch (e) {
			error = describe(e);
		} finally {
			busy = false;
		}
	}

	function onscroll() {
		if (!boxEl) return;
		atBottom = boxEl.scrollHeight - boxEl.scrollTop - boxEl.clientHeight < 24;
	}

	// automatsko pomicanje na dno samo dok je korisnik na dnu
	$effect(() => {
		void shown;
		if (!atBottom || !boxEl) return;
		void tick().then(() => {
			if (boxEl) boxEl.scrollTop = boxEl.scrollHeight;
		});
	});

	function clock(ts: string): string {
		const m = /T(\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?)/.exec(ts);
		return m ? m[1] : ts;
	}
</script>

<div class="fbar">
	<select aria-label={t('logovi.kontejner')} bind:value={container}>
		<option value="">{t('logovi.sviKontejneri')}</option>
		{#each containers as c (c)}<option value={c}>{c}</option>{/each}
	</select>
	<label class="check"><input type="checkbox" bind:checked={follow} aria-label={t('logovi.prati')} /> {t('logovi.prati')}</label>
	{#if !follow}
		<label for="tail" class="mu">{t('preuzet.logRedova')}</label>
		<select id="tail" bind:value={tail}>
			{#each TAILS as n (n)}<option value={n}>{n}</option>{/each}
		</select>
		<Btn disabled={busy} onclick={() => load(service, tail, container)}>{t('preuzet.logOsvjezi')}</Btn>
	{/if}
	<input
		type="text"
		class="q"
		spellcheck="false"
		placeholder={t('logovi.filtriraj')}
		aria-label={t('logovi.filtriraj')}
		bind:value={query}
		maxlength="200"
		onkeydown={onQueryKey}
	/>
</div>
{#if error}<div class="note bad" role="alert">{error}</div>{/if}
{#if ended}
	<div class="note end" role="status">
		<span>{ended.message}</span>
		{#if ended.resume && follow}<Btn onclick={() => epoch++}>{t('logovi.nastavi')}</Btn>{/if}
	</div>
{/if}
<div class="logbox" dir="ltr" data-testid="logbox" bind:this={boxEl} {onscroll} role="log" aria-live="off" tabindex="-1">
	{#each shown as l (l.id)}
		{#if l.kind === 'gap'}
			<div class="gap">{t('logovi.preskoceno', { n: l.dropped })}</div>
		{:else}
			<div>{#if l.ts}<span class="t">{clock(l.ts)}</span> {/if}{#if l.c}<span class="sv">{l.c.padEnd(12)}</span> {/if}<span
					class={l.lv}>{l.text}</span
				></div>
		{/if}
	{:else}
		<div class="mu0">{busy ? t('preuzet.logUcitavam') : follow && !ended ? t('logovi.cekam') : t('preuzet.logPrazno')}</div>
	{/each}
</div>
<div class="mu same">{t('logovi.istoKao', { naredba: sameAs })}</div>

<style>
	.fbar {
		display: flex;
		gap: 10px;
		align-items: center;
		margin-bottom: 12px;
		flex-wrap: wrap;
	}

	.fbar select {
		width: auto;
	}

	.fbar .q {
		margin-inline-start: auto;
		min-width: 220px;
		width: auto;
	}

	.check {
		display: inline-flex;
		gap: 6px;
		align-items: center;
		font-size: 12.5px;
		cursor: pointer;
	}

	.note {
		margin-bottom: 12px;
	}

	.note.end {
		display: flex;
		gap: 14px;
		align-items: center;
		justify-content: space-between;
	}

	.logbox {
		background: var(--scr);
		color: var(--scrtx);
		border: 2px solid var(--ink);
		font-size: 12px;
		line-height: 1.65;
		height: 460px;
		overflow: auto;
		padding: 10px 14px;
		direction: ltr;
		text-align: start;
	}

	.logbox div {
		white-space: pre;
	}

	.logbox .t {
		color: #6f8296;
	}

	.logbox .w {
		color: #ffcf7a;
	}

	.logbox .e {
		color: #ff9b9b;
	}

	.logbox .sv {
		color: #7fb4ff;
	}

	.logbox .gap {
		color: var(--scrmu);
		font-style: italic;
	}

	.mu0 {
		color: var(--scrmu);
	}

	.same {
		font-size: 12px;
		margin-top: 8px;
	}
</style>
