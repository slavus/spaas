import { describe, expect, it } from 'vitest';
import { l4Error, l4Keys, ownerChange, portSetChange, RESERVED_PORTS, type L4Draft } from './l4';

const draft = (p: Partial<L4Draft> = {}): L4Draft => ({
	port: 636,
	protocol: 'tcp',
	tls: 'none',
	sni: '',
	...p
});

describe('L4 provjere u GUI-ju (kao L4Ports na kontroleru)', () => {
	it('rezervirani portovi i raspon', () => {
		for (const p of RESERVED_PORTS) expect(l4Error(draft({ port: p }))).toBe('l4.portRezerviran');
		expect(l4Error(draft({ port: 2222 }), 2222)).toBe('l4.portRezerviran');
		expect(l4Error(draft({ port: 0 }))).toBe('l4.portNeispravan');
		expect(l4Error(draft({ port: 70000 }))).toBe('l4.portNeispravan');
		expect(l4Error(draft({ port: 1.5 }))).toBe('l4.portNeispravan');
		expect(l4Error(draft())).toBeNull();
	});

	it('UDP samo bez TLS-a, terminate traži SNI, SNI je ime hosta', () => {
		expect(l4Error(draft({ protocol: 'udp', tls: 'passthrough', sni: 'a.b.hr' }))).toBe('l4.udpBezTls');
		expect(l4Error(draft({ tls: 'terminate' }))).toBe('l4.sniObavezan');
		expect(l4Error(draft({ tls: 'passthrough', sni: 'a b' }))).toBe('l4.sniNeispravan');
		expect(l4Error(draft({ tls: 'none', sni: 'a.b.hr' }))).toBe('l4.sniBezTls');
		expect(l4Error(draft({ tls: 'terminate', sni: 'LDAP.Apps.Hr' }))).toBeNull();
	});

	it('promjena skupa portova (rekreacija Caddyja) i bez nje', () => {
		const now = l4Keys([
			{ key: '636/tcp', owner: 'route:ldap', tls: 'terminate', sni: 'ldap.a.hr' },
			{ key: '8443/tcp', owner: 'route:a', tls: 'passthrough', sni: 'a.hr' }
		]);
		expect(portSetChange(now, ['636/tcp', '8443/tcp'])).toEqual({ added: [], removed: [] });
		// druga ruta na istom portu (po SNI-ju) ne mijenja skup
		expect(portSetChange(now, ['636/tcp', '8443/tcp', '8443/tcp'])).toEqual({ added: [], removed: [] });
		expect(portSetChange(now, ['636/tcp', '1883/tcp'])).toEqual({ added: ['1883/tcp'], removed: ['8443/tcp'] });
	});

	it('promjena skupa za spremanje ili brisanje jednog vlasnika', () => {
		const listeners = [
			{ key: '636/tcp', owner: 'route:ldap', tls: 'terminate' as const, sni: 'ldap.a.hr' },
			{ key: '8443/tcp', owner: 'route:aa', tls: 'passthrough' as const, sni: 'a.hr' },
			{ key: '8443/tcp', owner: 'route:bb', tls: 'passthrough' as const, sni: 'b.hr' },
			{ key: '5433/tcp', owner: 'baza/0', tls: 'none' as const, sni: null },
			{ key: '5353/udp', owner: 'baza/1', tls: 'none' as const, sni: null }
		];
		// premještanje ldap s 636 na 637
		expect(ownerChange(listeners, (o) => o === 'route:ldap', ['637/tcp'])).toEqual({
			added: ['637/tcp'],
			removed: ['636/tcp']
		});
		// brisanje jedne od dvije rute na 8443: port ostaje
		expect(ownerChange(listeners, (o) => o === 'route:aa', [])).toEqual({ added: [], removed: [] });
		// servis: svi njegovi zapisi
		expect(ownerChange(listeners, (o) => o.startsWith('baza/'), ['5433/tcp'])).toEqual({
			added: [],
			removed: ['5353/udp']
		});
	});
});
