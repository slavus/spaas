import { describe, expect, it } from 'vitest';
import { level, matches, parseSse, Ring, stripAnsi } from './logs';

describe('logovi', () => {
	it('levels: greška, upozorenje i ostalo, bez obzira na velika i mala slova', () => {
		expect(level('2026-11-11 ERROR db: connection refused')).toBe('e');
		expect(level('[err] x')).toBe('e');
		expect(level('FATAL: boom')).toBe('e');
		expect(level('crit: disk')).toBe('e');
		expect(level('goroutine 1 [running]: panic: nil map')).toBe('e');
		expect(level('java.lang.IllegalStateException: x')).toBe('e');
		expect(level('WARN slow query')).toBe('w');
		expect(level('warning: deprecated')).toBe('w');
		expect(level('INFO started')).toBe('i');
		// samo prvih 200 znakova
		expect(level('x'.repeat(200) + ' ERROR')).toBe('i');
		// riječ unutar druge riječi nije razina
		expect(level('terror alert')).toBe('i');
	});

	it('filterCaseInsensitive: podniz bez obzira na velika i mala slova', () => {
		expect(matches('Connection REFUSED by peer', 'refused')).toBe(true);
		expect(matches('Connection refused', 'ReFuSeD')).toBe(true);
		expect(matches('ok', 'refused')).toBe(false);
		expect(matches('bilo što', '')).toBe(true);
	});

	it('ringKeeps2000: najstariji retci ispadaju', () => {
		const r = new Ring<number>(2000);
		for (let i = 0; i < 2500; i++) r.push(i);
		const all = r.items();
		expect(all).toHaveLength(2000);
		expect(all[0]).toBe(500);
		expect(all.at(-1)).toBe(2499);
		r.clear();
		expect(r.items()).toEqual([]);
	});

	it('stripAnsi uklanja boje i kontrolne znakove, ostavlja tekst', () => {
		expect(stripAnsi('\u001b[31mERROR\u001b[0m x\u0007')).toBe('ERROR x');
		expect(stripAnsi('\u001b]0;naslov\u0007tekst')).toBe('tekst');
		expect(stripAnsi('tab\tostaje')).toBe('tab\tostaje');
	});

	it('parseSse: događaji iz okvira data:, ostatak čeka sljedeći dio', () => {
		const a = parseSse('data:{"type":"line","text":"a"}\n\ndata: {"type":"gap","dropped":3}\n\ndata:{"ty');
		expect(a.events).toEqual([
			{ type: 'line', text: 'a' },
			{ type: 'gap', dropped: 3 }
		]);
		expect(a.rest).toBe('data:{"ty');
		const b = parseSse(a.rest + 'pe":"end","reason":"timeout"}\r\n\r\n');
		expect(b.events).toEqual([{ type: 'end', reason: 'timeout' }]);
		expect(b.rest).toBe('');
	});
});
