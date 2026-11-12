import { describe, expect, it } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/svelte';
import { t } from '#lib/i18n/t.ts';
import LineChart from './LineChart.svelte';
import Sparkline from './Sparkline.svelte';
import { niceMax, segments, timeLabels } from './scale';

const pts = (values: (number | null)[], step = 60) => ({ from: 1_700_000_000, step, values });

describe('scale', () => {
	it('gapSplitsLine: null prekida liniju u zasebne dijelove', () => {
		const s = segments(pts([1, 2, null, 3, 4, null, null, 5]), 70, 10, 10);
		expect(s).toHaveLength(3);
		expect(s[0].split(' ')).toHaveLength(2);
		expect(s[1].split(' ')).toHaveLength(2);
		// osamljena točka je kratka crta (dvije točke), ne nevidljiva polilinija
		expect(s[2].split(' ')).toHaveLength(2);
	});

	it('segments: y raste prema dolje, vrijednost iznad max je na vrhu', () => {
		const [s] = segments(pts([0, 20]), 10, 100, 10);
		expect(s).toBe('0.0,100.0 10.0,0.0');
	});

	it('niceMaxRounds: zaokružuje na 1, 2, 2,5 ili 5 × 10^n uz prostor iznad vrha', () => {
		expect(niceMax([0.3, null, 0.7])).toBe(1);
		expect(niceMax([3.1])).toBe(5);
		expect(niceMax([17])).toBe(20);
		expect(niceMax([90])).toBe(200);
		expect(niceMax([420, null])).toBe(500);
		expect(niceMax([], 10)).toBe(10);
		expect(niceMax([null, NaN])).toBe(1);
	});

	it('timeLabels: 24 h i 1 h relativno, završava sa „sada“', () => {
		const l24 = timeLabels('24h', 1_700_000_000).map((x) => x.replace(/\s/g, ' '));
		expect(l24[0]).toMatch(/^[-−]24 h$/);
		expect(l24[1]).toMatch(/^[-−]12 h$/);
		expect(l24[2]).toBe(t('graf.sada'));
		const l1 = timeLabels('1h', 1_700_000_000).map((x) => x.replace(/\s/g, ' '));
		expect(l1[0]).toMatch(/^[-−]60 min$/);
		expect(timeLabels('7d', 1_700_000_000)).toHaveLength(3);
	});
});

describe('LineChart', () => {
	it('hotLineDrawn: isprekidana linija praga samo kad je zadan', () => {
		const { container, unmount } = render(LineChart, {
			points: pts([10, 20, 30]),
			unit: '%',
			max: 100,
			hot: 75,
			label: 'CPU'
		});
		const hot = container.querySelector('line[data-hot]');
		expect(hot).not.toBeNull();
		// 75 % od 100 na visini crteža 150 - 8 - 20 = 122: y = 8 + 122 - 91,5
		expect(Number(hot?.getAttribute('y1'))).toBeCloseTo(8 + 122 - 0.75 * 122, 3);
		unmount();
		const { container: c2 } = render(LineChart, { points: pts([10, 20]), unit: '%', max: 100, label: 'CPU' });
		expect(c2.querySelector('line[data-hot]')).toBeNull();
	});

	it('gap u grafu: dvije polilinije', () => {
		const { container } = render(LineChart, { points: pts([1, 2, null, 3, 4]), unit: '', label: 'x' });
		expect(container.querySelectorAll('polyline[data-seg]')).toHaveLength(2);
	});

	it('ariaSummary: role img sa zadnjom, najvećom i prosječnom vrijednošću', () => {
		render(LineChart, { points: pts([10, null, 30, 20]), unit: '%', max: 100, label: 'CPU' });
		const img = screen.getByRole('img');
		expect(img).toHaveAttribute(
			'aria-label',
			t('graf.sazetak', { naziv: 'CPU', zadnje: '20 %', najvise: '30 %', prosjek: '20 %' })
		);
	});

	it('ariaSummary bez podataka', () => {
		render(LineChart, { points: pts([null, null]), unit: '%', label: 'CPU' });
		expect(screen.getByRole('img')).toHaveAttribute('aria-label', t('graf.nemaPodatakaZa', { naziv: 'CPU' }));
	});

	it('keyboardMovesCursor: strelice pomiču točku, očitanje pokazuje vrijednost', async () => {
		const { container } = render(LineChart, { points: pts([5, 6, 7]), unit: '%', max: 100, label: 'CPU' });
		const slider = screen.getByRole('slider');
		expect(container.querySelector('line.cur')).toBeNull();
		await fireEvent.keyDown(slider, { key: 'ArrowLeft' });
		expect(slider).toHaveAttribute('aria-valuenow', '2');
		expect(slider.getAttribute('aria-valuetext')).toMatch(/^7 %/);
		await fireEvent.keyDown(slider, { key: 'ArrowLeft' });
		expect(slider).toHaveAttribute('aria-valuenow', '1');
		expect(slider.getAttribute('aria-valuetext')).toMatch(/^6 %/);
		expect(container.querySelector('line.cur')).not.toBeNull();
		await fireEvent.keyDown(slider, { key: 'Home' });
		expect(slider).toHaveAttribute('aria-valuenow', '0');
		await fireEvent.keyDown(slider, { key: 'Escape' });
		expect(container.querySelector('line.cur')).toBeNull();
	});
});

describe('Sparkline', () => {
	it('praznina prekida liniju; bez oznake skrivena čitačima', () => {
		const { container } = render(Sparkline, { values: [1, 2, null, 3, 4] });
		expect(container.querySelectorAll('polyline')).toHaveLength(2);
		expect(container.querySelector('svg')).toHaveAttribute('aria-hidden', 'true');
	});
});

describe('LineChart (popravci)', () => {
	it('readoutShowsDateForLongRange: za raspon dulji od 12 h očitanje ima i datum', async () => {
		const day = { from: 1_700_000_000, step: 3600, values: [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14] };
		render(LineChart, { points: day, unit: '%', max: 100, label: 'CPU' });
		const slider = screen.getByRole('slider');
		await fireEvent.keyDown(slider, { key: 'Home' });
		// datum (dan i mjesec) uz sat
		expect(slider.getAttribute('aria-valuetext')).toMatch(/\d{1,2}\.\s?\d{1,2}\./);
	});

	it('kratki raspon: samo sat', async () => {
		render(LineChart, { points: pts([1, 2, 3]), unit: '%', max: 100, label: 'CPU' });
		const slider = screen.getByRole('slider');
		await fireEvent.keyDown(slider, { key: 'Home' });
		expect(slider.getAttribute('aria-valuetext')).not.toMatch(/\d{1,2}\.\s?\d{1,2}\./);
	});

	it('summaryOutsideSlider: sažetak (img) nije unutar klizača, klizač ga navodi', () => {
		render(LineChart, { points: pts([1, 2]), unit: '%', max: 100, label: 'CPU' });
		const img = screen.getByRole('img');
		const slider = screen.getByRole('slider');
		expect(slider.contains(img)).toBe(false);
		expect(slider.getAttribute('aria-describedby')).toBe(img.id);
	});
});

describe('Sparkline: osamljena točka', () => {
	it('vidljiva kao kratka crta (±1 px)', () => {
		const { container } = render(Sparkline, { values: [null, 5, null], width: 100, height: 20 });
		const pts = container.querySelector('polyline')!.getAttribute('points')!.split(' ');
		expect(pts).toHaveLength(2);
		expect(Number(pts[1].split(',')[0]) - Number(pts[0].split(',')[0])).toBeCloseTo(2, 5);
	});
});
