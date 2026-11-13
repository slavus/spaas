import { describe, expect, it } from 'vitest';
import {
	RUNTIMES,
	baseDomainChanged,
	dnsComplete,
	dnsFields,
	dnsNeedsCaddyUpgrade,
	dnsRequest,
	generalDirty,
	generalForm,
	generalRequest,
	gitChangeReady,
	remoteRequest,
	type GitChange
} from './cluster';
import { VIEW } from './clusterFixture';

describe('cluster', () => {
	it('formRoundTrip', () => {
		const f = generalForm(VIEW);
		expect(generalDirty(VIEW, f)).toBe(false);
		expect(generalRequest(VIEW, f)).toEqual({
			expectedHead: 'abc1234',
			baseDomain: 'apps.example.com',
			acmeEmail: 'ops@example.com',
			defaultLanguage: 'hr'
		});
		const changed = {
			...f,
			baseDomain: '  Novi.Example.COM ',
			acmeEmail: ' a@b.example ',
			defaultLanguage: 'en'
		};
		expect(generalDirty(VIEW, changed)).toBe(true);
		expect(baseDomainChanged(VIEW, changed)).toBe(true);
		expect(generalRequest(VIEW, changed)).toEqual({
			expectedHead: 'abc1234',
			baseDomain: 'novi.example.com',
			acmeEmail: 'a@b.example',
			defaultLanguage: 'en'
		});
		// samo jezik: domena se ne mijenja
		expect(baseDomainChanged(VIEW, { ...f, defaultLanguage: 'de' })).toBe(false);
	});

	it('dnsShowsSetNotValue', () => {
		const fields = dnsFields(VIEW, 'hetzner', {});
		expect(fields).toEqual([{ key: 'DNS_API_TOKEN', set: true, value: '' }]);
		// drugi provider: ništa nije postavljeno
		expect(dnsFields(VIEW, 'route53', {}).every((x) => !x.set)).toBe(true);
		// edge nedostupan: nepoznato, ne „postavljeno“
		expect(dnsFields({ ...VIEW, dnsTokenSet: null }, 'hetzner', {})[0].set).toBe(false);
		expect(
			dnsComplete(VIEW, 'route53', {
				AWS_ACCESS_KEY_ID: 'A',
				AWS_SECRET_ACCESS_KEY: 'B'
			})
		).toBe(false);
		const values = {
			AWS_ACCESS_KEY_ID: ' A ',
			AWS_SECRET_ACCESS_KEY: 'B',
			AWS_REGION: 'eu-central-1',
			DNS_API_TOKEN: 'x'
		};
		expect(dnsComplete(VIEW, 'route53', values)).toBe(true);
		// samo varijable odabranog providera
		expect(dnsRequest(VIEW, 'route53', values)).toEqual({
			expectedHead: 'abc1234',
			provider: 'route53',
			values: {
				AWS_ACCESS_KEY_ID: 'A',
				AWS_SECRET_ACCESS_KEY: 'B',
				AWS_REGION: 'eu-central-1'
			}
		});
		// cloudflare i route53 traže spaas/caddy 0.6.0
		expect(dnsNeedsCaddyUpgrade(VIEW, 'cloudflare')).toBe(true);
		expect(dnsNeedsCaddyUpgrade(VIEW, 'hetzner')).toBe(false);
		expect(dnsNeedsCaddyUpgrade({ ...VIEW, caddyImage: 'spaas/caddy:0.6.0' }, 'route53')).toBe(false);
		// registry ime (ghcr.io/<vlasnik>/spaas-caddy:<tag>) je isti spaas Caddy
		expect(dnsNeedsCaddyUpgrade({ ...VIEW, caddyImage: 'ghcr.io/slavus/spaas-caddy:0.6.0' }, 'route53')).toBe(false);
		expect(dnsNeedsCaddyUpgrade({ ...VIEW, caddyImage: 'ghcr.io/slavus/spaas-caddy:0.5.0' }, 'route53')).toBe(true);
		expect(dnsNeedsCaddyUpgrade({ ...VIEW, caddyImage: 'ghcr.io/x/not-spaas-caddy:9.0.0' }, 'route53')).toBe(true);
	});

	it('runtimeOthersDisabled', () => {
		expect(RUNTIMES.filter((r) => r.enabled).map((r) => r.id)).toEqual(['docker']);
		expect(RUNTIMES.map((r) => r.id)).toEqual(['docker', 'podman', 'k3s']);
	});

	it('gitChangeNeedsFingerprintConfirm', () => {
		const url = 'ssh://git@novi.example.com/klaster.git';
		const probe = {
			url,
			hostKey: 'ssh-ed25519 AAAA',
			fingerprint: 'SHA256:abc',
			reachable: true,
			empty: true,
			containsHead: false,
			behind: false,
			error: null
		};
		const c: GitChange = { url, probe, confirmed: false };
		expect(gitChangeReady(c)).toBe(false);
		expect(gitChangeReady({ ...c, confirmed: true })).toBe(true);
		// druga adresa nakon provjere: treba ponovna provjera
		expect(gitChangeReady({ ...c, url: url + 'x', confirmed: true })).toBe(false);
		// remote koji zaostaje: kontroler gura fast-forward
		expect(gitChangeReady({ ...c, confirmed: true, probe: { ...probe, empty: false, behind: true } })).toBe(true);
		// remote s tuđom poviješću
		expect(
			gitChangeReady({
				...c,
				confirmed: true,
				probe: { ...probe, empty: false, containsHead: false }
			})
		).toBe(false);
		expect(
			gitChangeReady({
				...c,
				confirmed: true,
				probe: { ...probe, reachable: false }
			})
		).toBe(false);
		expect(remoteRequest(VIEW, { ...c, confirmed: true })).toEqual({
			url,
			hostKey: 'ssh-ed25519 AAAA',
			expectedHead: 'abc1234'
		});
	});
});
