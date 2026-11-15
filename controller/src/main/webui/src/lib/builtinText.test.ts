import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { BUILTIN_PROFILE_DESCRIPTIONS, BUILTIN_TEMPLATE_DESCRIPTIONS, profileDescription, templateDescription } from './builtinText';
import { addCatalog, locale } from './i18n/locale.svelte';
import en from './i18n/en.json';
import hr from './i18n/hr.json';

// Da su zadani opisi točno oni iz resursa poslužitelja, provjerava BuiltinTextTest (Java).
describe('opisi ugrađenih profila i predložaka', () => {
	beforeEach(() => {
		addCatalog('en', en);
		locale.lang = 'en';
	});
	afterEach(() => {
		locale.lang = 'hr';
	});

	it('builtinDescriptionsTranslatedById: zadani opis ide kroz katalog, izmijenjeni i vlastiti ostaju', () => {
		expect(profileDescription('base', BUILTIN_PROFILE_DESCRIPTIONS.base)).toBe(en.profili.opisi.base);
		expect(profileDescription('base', 'Moj opis')).toBe('Moj opis');
		expect(profileDescription('gpu', 'GPU node')).toBe('GPU node');
		expect(profileDescription('db', null)).toBe('');
		expect(templateDescription('garage', BUILTIN_TEMPLATE_DESCRIPTIONS.garage)).toBe(en.novi.opisiPredlozaka.garage);
		expect(templateDescription('garage', 'S3 tima')).toBe('S3 tima');
		expect(en.profili.opisi.small).not.toMatch(/[čćšžđ]/);
	});

	it('legacyEdgeDescriptionStillTranslated: repo postavljen prije preimenovanja (edge → gateway) zadržava stari opis', () => {
		expect(profileDescription('edge', 'Edge node s Caddyjem (80/tcp, 443/tcp, 443/udp i međuspremnici za HTTP/3)')).toBe(
			en.profili.opisi.edge
		);
	});

	it('croatianKeepsServerText: hrvatski katalog čuva postojeći tekst', () => {
		for (const [id, text] of Object.entries(BUILTIN_PROFILE_DESCRIPTIONS))
			expect((hr.profili.opisi as Record<string, string>)[id]).toBe(text);
		expect(hr.novi.opisiPredlozaka.garage).toBe(BUILTIN_TEMPLATE_DESCRIPTIONS.garage);
	});
});
