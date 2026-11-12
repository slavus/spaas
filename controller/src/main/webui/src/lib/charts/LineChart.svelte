<script lang="ts" module>
	let seq = 0;
</script>

<script lang="ts">
	import { t } from '../i18n/t';
	import type { Points, Range } from '../metrics';
	import { niceMax, pointTime, segments, timeLabels } from './scale';

	/**
	 * Graf vremenske serije kao `chart()` u mockupu: tri vodoravne crte, dither ispuna, isprekidana narančasta linija
	 * praga (`hot`). Praznine (null) prekidaju liniju. Mišem ili strelicama (fokus na grafu) bira se točka: okomita
	 * crta i očitanje vrijednosti i vremena. Bez animacije (spec §17).
	 */
	interface Props {
		points: Points;
		/** jedinica uz brojeve osi i očitanja (npr. `%`); zanemaruje se uz `fmt` */
		unit: string;
		/** vrh osi; bez njega zaokružen najveći iznos */
		max?: number;
		/** linija praga */
		hot?: number;
		tone?: 'ink' | 'err';
		height?: number;
		/** naslov grafa za čitače zaslona */
		label: string;
		/** raspon za oznake vremena; bez njega iz duljine serije */
		range?: Range;
		/** formatiranje vrijednosti (npr. bajtovi); zadano broj i `unit` */
		fmt?: (v: number) => string;
	}

	let { points, unit, max, hot, tone = 'ink', height = 150, label, range, fmt }: Props = $props();

	const W = 560;
	const L = 52;
	const R = 6;
	const T = 8;
	const B = 20;
	const PW = W - L - R;
	const PH = $derived(height - T - B);
	const id = `lc${++seq}`;

	const axisNum = new Intl.NumberFormat('hr-HR', { maximumFractionDigits: 1 });
	const show = (v: number) => (fmt ? fmt(v) : `${axisNum.format(v)}${unit ? ` ${unit}` : ''}`);

	const values = $derived(points.values);
	const known = $derived(values.filter((v): v is number => v != null && Number.isFinite(v)));
	const top = $derived(max ?? niceMax([...known, hot ?? 0]));
	const segs = $derived(segments(points, PW, PH, top));
	const span = $derived(points.step * Math.max(values.length, 1));
	const inferred = $derived<Range>(
		span <= 3600 * 1.5 ? '1h' : span <= 86400 * 1.5 ? '24h' : span <= 7 * 86400 * 1.5 ? '7d' : span <= 30 * 86400 * 1.5 ? '30d' : '90d'
	);
	const labels = $derived(timeLabels(range ?? inferred, points.from + span));

	const summary = $derived.by(() => {
		if (known.length === 0) return t('graf.nemaPodatakaZa', { naziv: label });
		const last = [...values].reverse().find((v) => v != null) as number;
		const avg = known.reduce((a, b) => a + b, 0) / known.length;
		return t('graf.sazetak', {
			naziv: label,
			zadnje: show(last),
			najvise: show(Math.max(...known)),
			prosjek: show(avg)
		});
	});

	/** indeks odabrane točke (mišem ili strelicama); null bez odabira */
	let cursor = $state<number | null>(null);
	let svgEl = $state<SVGSVGElement | null>(null);

	const xOf = (i: number) => L + (values.length > 1 ? (i / (values.length - 1)) * PW : PW / 2);
	const yOf = (v: number) => T + PH - (Math.max(0, Math.min(v, top)) / (top > 0 ? top : 1)) * PH;

	const readout = $derived.by(() => {
		if (cursor == null || cursor >= values.length) return null;
		const v = values[cursor];
		const time = pointTime(points.from + cursor * points.step, span);
		return { v, time, text: `${v == null ? t('graf.praznina') : show(v)} · ${time}` };
	});

	function move(e: PointerEvent) {
		if (!svgEl || values.length === 0) return;
		const r = svgEl.getBoundingClientRect();
		if (r.width <= 0) return;
		const x = ((e.clientX - r.left) / r.width) * W;
		const i = Math.round(((x - L) / PW) * (values.length - 1));
		cursor = Math.max(0, Math.min(values.length - 1, i));
	}

	function key(e: KeyboardEvent) {
		const n = values.length;
		if (n === 0) return;
		const cur = cursor ?? n - 1;
		let next: number | null = null;
		if (e.key === 'ArrowLeft') next = cursor == null ? n - 1 : Math.max(0, cur - 1);
		else if (e.key === 'ArrowRight') next = cursor == null ? n - 1 : Math.min(n - 1, cur + 1);
		else if (e.key === 'Home') next = 0;
		else if (e.key === 'End') next = n - 1;
		else if (e.key === 'Escape') {
			cursor = null;
			return;
		}
		if (next != null) {
			e.preventDefault();
			cursor = next;
		}
	}
</script>

<div class="lc" class:err={tone === 'err'}>
	<div class="readout" aria-hidden="true">{readout?.text ?? ''}</div>
	<!-- sažetak je zaseban element (img), a klizač za kursor ga samo navodi (aria-describedby) -->
	<span class="sr" role="img" id="{id}-sum" aria-label={summary}></span>
	<div
		class="focus"
		role="slider"
		tabindex="0"
		aria-describedby="{id}-sum"
		aria-label={t('graf.kursor', { naziv: label })}
		aria-valuemin={0}
		aria-valuemax={Math.max(0, values.length - 1)}
		aria-valuenow={cursor ?? Math.max(0, values.length - 1)}
		aria-valuetext={readout?.text ?? summary}
		onkeydown={key}
		onblur={() => (cursor = null)}
	>
		<svg
			bind:this={svgEl}
			viewBox="0 0 {W} {height}"
			width="100%"
			aria-hidden="true"
			onpointermove={move}
			onpointerleave={() => (cursor = null)}
		>
			<defs>
				<pattern id={id} width="3" height="3" patternUnits="userSpaceOnUse">
					<circle cx="1" cy="1" r=".75" class="dot" />
				</pattern>
			</defs>
			{#each [0, 0.5, 1] as f (f)}
				<line
					x1={L}
					x2={L + PW}
					y1={T + PH - f * PH}
					y2={T + PH - f * PH}
					class="grid"
					stroke-dasharray={f ? '3 3' : undefined}
				/>
				<text x={L - 6} y={T + PH - f * PH + 4} text-anchor="end" class="ax">{show(top * f)}</text>
			{/each}
			{#if hot != null && hot <= top}
				<line x1={L} x2={L + PW} y1={yOf(hot)} y2={yOf(hot)} class="hot" stroke-dasharray="6 3" data-hot />
			{/if}
			{#each labels as l, i (i)}
				<text
					x={L + (i / (labels.length - 1)) * PW}
					y={height - 4}
					class="ax"
					text-anchor={i === 0 ? 'start' : i === labels.length - 1 ? 'end' : 'middle'}>{l}</text
				>
			{/each}
			<g transform="translate({L} {T})">
				{#each segs as s, i (i)}
					{@const first = s.split(' ')[0].split(',')[0]}
					{@const last = s.split(' ').at(-1)?.split(',')[0]}
					<polygon points="{first},{PH} {s} {last},{PH}" fill="url(#{id})" opacity=".55" />
					<polyline points={s} class="line" data-seg />
				{/each}
			</g>
			{#if known.length === 0}
				<text x={L + PW / 2} y={T + PH / 2} text-anchor="middle" class="ax">{t('graf.nemaPodataka')}</text>
			{/if}
			{#if readout}
				<line x1={xOf(cursor ?? 0)} x2={xOf(cursor ?? 0)} y1={T} y2={T + PH} class="cur" />
				{#if readout.v != null}
					<circle cx={xOf(cursor ?? 0)} cy={yOf(readout.v)} r="4" class="mark" />
				{/if}
			{/if}
		</svg>
	</div>
</div>

<style>
	.lc {
		--c: var(--ink);
		position: relative;
	}

	.lc.err {
		--c: var(--err);
	}

	.readout {
		position: absolute;
		right: 6px;
		top: -2px;
		font-size: 11.5px;
		background: var(--white);
		padding: 0 4px;
		min-height: 1em;
		pointer-events: none;
	}

	.sr {
		position: absolute;
		width: 1px;
		height: 1px;
		overflow: hidden;
		clip: rect(0 0 0 0);
		white-space: nowrap;
	}

	.focus:focus-visible {
		outline: 2px dashed var(--or);
		outline-offset: 3px;
	}

	svg {
		display: block;
		font-family: var(--mono);
		touch-action: pan-y;
	}

	.grid {
		stroke: var(--soft);
	}

	.ax {
		font-size: 10.5px;
		fill: var(--mu);
	}

	.hot {
		stroke: var(--or);
	}

	.dot {
		fill: var(--c);
	}

	.line {
		fill: none;
		stroke: var(--c);
		stroke-width: 1.8;
		stroke-linejoin: round;
	}

	.cur {
		stroke: var(--ink);
		stroke-width: 1;
	}

	.mark {
		fill: var(--c);
		stroke: var(--white);
		stroke-width: 2;
	}
</style>
