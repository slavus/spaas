import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/svelte';
import { createRawSnippet } from 'svelte';
import Meter from './Meter.svelte';
import Slider from './Slider.svelte';
import Panel from './Panel.svelte';
import { t } from '../i18n/t';

describe('ui', () => {
	it('Meter nema ručku ni role slider', () => {
		const { container } = render(Meter, { value: 80 });
		expect(container.querySelector('[role="slider"]')).toBeNull();
		expect(container.querySelector('input')).toBeNull();
		const meter = container.querySelector('.meter');
		expect(meter).not.toBeNull();
		expect(meter).toHaveClass('hot');
	});

	it('Meter do 75% nije narančast', () => {
		const { container } = render(Meter, { value: 75 });
		expect(container.querySelector('.meter')).not.toHaveClass('hot');
	});

	it('Slider je input range s oznakom', () => {
		const { container } = render(Slider, { value: 512, min: 128, max: 2048, step: 128, label: '512 MB' });
		const input = container.querySelector('input');
		expect(input).not.toBeNull();
		expect(input).toHaveAttribute('type', 'range');
		expect(input).toHaveValue('512');
		expect(screen.getByText('512 MB')).toHaveClass('tip');
		expect(container.querySelector('.ticks')).not.toBeNull();
	});

	it('Panel prikazuje legendu', () => {
		const children = createRawSnippet(() => ({ render: () => '<p>sadržaj</p>' }));
		const { container } = render(Panel, { legend: 'servisi', sub: '3 servisa', children });
		const legend = container.querySelector('fieldset > legend');
		expect(legend).not.toBeNull();
		expect(legend).toHaveTextContent('servisi');
		expect(legend).toHaveTextContent('3 servisa');
		expect(screen.getByText('sadržaj')).toBeInTheDocument();
	});

	it('t vraća hrvatski tekst i ključ kad prijevoda nema', () => {
		expect(t('greska.konflikt')).toBe('Netko je u međuvremenu promijenio konfiguraciju. Osvježi i ponovi.');
		expect(t('nav.pregled')).toBe('Pregled');
		expect(t('nepostojeci.kljuc')).toBe('nepostojeci.kljuc');
	});
});
