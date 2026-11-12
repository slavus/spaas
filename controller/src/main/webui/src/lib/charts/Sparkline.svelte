<script lang="ts">
	/**
	 * Sparkline kao `spark()` u mockupu: tanka linija bez osi, ljestvica od najmanje do najveće vrijednosti. Praznine
	 * (null) prekidaju liniju. Brojevi su u susjednim stupcima tablice, pa je bez `label` skrivena čitačima zaslona.
	 */
	interface Props {
		values: (number | null)[];
		tone?: 'ink' | 'err' | 'hot';
		width?: number;
		height?: number;
		/** opis za čitače zaslona; bez njega je ukras */
		label?: string;
	}

	let { values, tone = 'ink', width = 200, height = 28, label }: Props = $props();

	const lines = $derived.by(() => {
		const known = values.filter((v): v is number => v != null && Number.isFinite(v));
		if (known.length === 0) return [];
		const mx = Math.max(...known) * 1.15;
		const mn = Math.min(...known) * 0.85;
		const span = mx - mn || 1;
		const n = values.length;
		const out: string[] = [];
		let cur: string[] = [];
		values.forEach((v, i) => {
			if (v == null || !Number.isFinite(v)) {
				if (cur.length) out.push(cur.join(' '));
				cur = [];
				return;
			}
			const x = n > 1 ? (i / (n - 1)) * width : width / 2;
			cur.push(`${x.toFixed(1)},${(height - 2 - ((v - mn) / span) * (height - 4)).toFixed(1)}`);
		});
		if (cur.length) out.push(cur.join(' '));
		// osamljena točka: kratka vodoravna crta (±1 px), inače se ne vidi
		return out.map((s) => {
			if (s.includes(' ')) return s;
			const [x, y] = s.split(',').map(Number);
			return `${(x - 1).toFixed(1)},${y.toFixed(1)} ${(x + 1).toFixed(1)},${y.toFixed(1)}`;
		});
	});
</script>

<svg
	class="sp {tone}"
	viewBox="0 0 {width} {height}"
	width="100%"
	{height}
	preserveAspectRatio="none"
	role={label ? 'img' : undefined}
	aria-label={label}
	aria-hidden={label ? undefined : 'true'}
>
	{#each lines as l, i (i)}
		<polyline points={l} />
	{/each}
</svg>

<style>
	.sp {
		display: block;
	}

	polyline {
		fill: none;
		stroke: var(--ink);
		stroke-width: 1.5;
		vector-effect: non-scaling-stroke;
	}

	.err polyline {
		stroke: var(--err);
	}

	.hot polyline {
		stroke: var(--or);
	}
</style>
