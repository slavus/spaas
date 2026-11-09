import { describe, expect, it } from 'vitest';
import {
	applyImport,
	duplicateKeys,
	envRowsFrom,
	generateSecret,
	importPreview,
	isSecretKey,
	MASK,
	parseEnv,
	rowsToText,
	textToRows,
	type EnvRow
} from './env';

const row = (key: string, value: string, extra: Partial<EnvRow> = {}): EnvRow => ({
	key,
	value,
	secret: isSecretKey(key),
	existing: true,
	hidden: false,
	comment: null,
	...extra
});

describe('parseEnv (uvoz zalijepljenog .env)', () => {
	it('importHandlesExportQuotesCrlfAndDuplicates', () => {
		const text = [
			'# baza',
			'export DB_HOST=db',
			"DB_USER='app user'",
			'DB_NAME="app # ime"',
			'TZ=Europe/Zagreb # zona',
			'',
			'export   API_TOKEN = abc',
			'nije varijabla',
			'1BAD=x',
			"OPEN='bez kraja",
			'DB_HOST=db2',
			'EMPTY='
		].join('\r\n');

		const p = parseEnv(text);

		expect(p.entries.map((e) => [e.key, e.value])).toEqual([
			['DB_HOST', 'db2'],
			['DB_USER', 'app user'],
			['DB_NAME', 'app # ime'],
			['TZ', 'Europe/Zagreb'],
			['API_TOKEN', 'abc'],
			['EMPTY', '']
		]);
		expect(p.entries[0].comment).toBe('# baza');
		// komentar iza nenavodne vrijednosti ne nestaje: postaje red komentara prije varijable
		expect(p.entries[3].comment).toBe('# zona');
		expect(p.entries[4].comment).toBe('');
		expect(p.duplicates).toEqual(['DB_HOST']);
		// razlog je vrsta greške i ključ, nikad vrijednost
		expect(p.invalid).toEqual([
			{ line: 8, kind: 'format' },
			{ line: 9, kind: 'format' },
			{ line: 10, kind: 'quote', key: 'OPEN' }
		]);
	});

	it('pregled uvoza razlikuje nove, promijenjene, iste, duple i neispravne', () => {
		const rows = [row('DB_HOST', 'db'), row('TZ', 'UTC'), row('DB_PASSWORD', '', { hidden: true })];
		const preview = importPreview(rows, 'DB_HOST=db\nTZ=Europe/Zagreb\nDB_PASSWORD=nova\nNOVI=1\nNOVI=2\n???\n');

		expect(preview.added).toEqual(['NOVI']);
		expect(preview.changed).toEqual(['TZ', 'DB_PASSWORD']);
		expect(preview.same).toEqual(['DB_HOST']);
		expect(preview.duplicates).toEqual(['NOVI']);
		expect(preview.invalid.map((i) => i.line)).toEqual([6]);

		const after = applyImport(rows, preview);
		expect(after.map((r) => [r.key, r.value, r.existing])).toEqual([
			['DB_HOST', 'db', true],
			['TZ', 'Europe/Zagreb', true],
			['DB_PASSWORD', 'nova', true],
			['NOVI', '2', false]
		]);
		expect(after[2].secret).toBe(true);
	});

	it('uvoz oznake skrivene tajne ne mijenja postojeću tajnu', () => {
		const rows = [row('DB_PASSWORD', '', { hidden: true })];
		const preview = importPreview(rows, `DB_PASSWORD=${MASK}\n`);
		expect(preview.same).toEqual(['DB_PASSWORD']);
		expect(applyImport(rows, preview)[0].value).toBe('');
	});
});

describe('tekstni način', () => {
	it('textModeRoundTripPreservesComments', () => {
		const rows: EnvRow[] = [
			row('DB_HOST', 'db', { comment: '# baza\n' }),
			row('DB_PASSWORD', '', { hidden: true, comment: '#DB_PASSWORD=••••' }),
			row('KEYCLOAK_HOSTNAME', 'auth.example.org', { secret: false }),
			row('SMTP_LOGIN', 'ana', { secret: true, comment: '' }),
			row('MOTD', 'dobar dan', { existing: false })
		];
		const text = rowsToText(rows, '# kraj');

		expect(text).toBe(
			[
				'# baza',
				'',
				'DB_HOST=db',
				'#DB_PASSWORD=••••',
				`DB_PASSWORD=${MASK}`,
				'# spaas:plain KEYCLOAK_HOSTNAME',
				'KEYCLOAK_HOSTNAME=auth.example.org',
				'',
				'# spaas:secret SMTP_LOGIN',
				'SMTP_LOGIN=ana',
				"MOTD='dobar dan'",
				'# kraj',
				''
			].join('\n')
		);
		expect(text).not.toContain('tajna-vrijednost');

		const back = textToRows(text, rows);
		expect(back.invalid).toEqual([]);
		expect(back.duplicates).toEqual([]);
		expect(back.rows).toEqual(rows);
		expect(back.footer).toBe('# kraj');
		expect(rowsToText(back.rows, back.footer)).toBe(text);
	});

	it('promijenjena oznaka skrivene tajne je nova vrijednost, a oznaka za nov ključ je greška', () => {
		const rows = [row('DB_PASSWORD', '', { hidden: true })];
		const edited = textToRows(`DB_PASSWORD=nova-lozinka\nNEW_SECRET=${MASK}\n`, rows);

		expect(edited.rows[0]).toMatchObject({ key: 'DB_PASSWORD', value: 'nova-lozinka', hidden: true });
		expect(edited.invalid).toEqual([{ line: 2, kind: 'mask', key: 'NEW_SECRET' }]);
	});

	it('vrijednost s jednostrukim navodnikom ide u dvostruke i vraća se ista', () => {
		const rows = [row('MSG', "it's", { existing: false })];
		expect(textToRows(rowsToText(rows, null), rows).rows).toEqual(rows);
	});
});

describe('tablica', () => {
	it('envRowsFrom: tajna bez vrijednosti je skrivena, komentar ostaje', () => {
		expect(
			envRowsFrom([
				{ key: 'A', value: '1', secret: false, comment: '# a' },
				{ key: 'DB_PASSWORD', value: null, secret: true }
			])
		).toEqual([
			{ key: 'A', value: '1', secret: false, existing: true, hidden: false, comment: '# a' },
			{ key: 'DB_PASSWORD', value: '', secret: true, existing: true, hidden: true, comment: null }
		]);
	});

	it('duplicateKeys vraća ključeve koji se ponavljaju', () => {
		expect(duplicateKeys([row('A', '1'), row(' A ', '2'), row('B', '3'), row('', '')])).toEqual(['A']);
	});

	it('isSecretKey prati kontroler (PASS, SECRET, KEY, TOKEN, PW na kraju)', () => {
		for (const k of ['DB_PASSWORD', 'api_token', 'SSH_KEY', 'MY_SECRET', 'LDAP_PW', 'MYSQL_PWD', 'PW'])
			expect(isSecretKey(k), k).toBe(true);
		for (const k of ['TZ', 'PWD', 'PW_POLICY_URL', 'HOST']) expect(isSecretKey(k), k).toBe(false);
	});
});

describe('generateSecret', () => {
	it('generatedSecretIs32AlphaNum', () => {
		for (let i = 0; i < 50; i++) expect(generateSecret()).toMatch(/^[A-Za-z0-9]{32}$/);
		expect(new Set(Array.from({ length: 20 }, () => generateSecret())).size).toBe(20);
	});

	it('odbacuje bajtove iznad 247 (bez pristranosti modula)', () => {
		// prvi poziv: samo bajtovi 248..255 (svi odbačeni), zatim 0..61 → abeceda redom
		let call = 0;
		const fill = (a: Uint8Array) => {
			for (let i = 0; i < a.length; i++) a[i] = call === 0 ? 248 + (i % 8) : i % 62;
			call++;
			return a;
		};
		const s = generateSecret(fill);
		expect(s).toBe('ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef');
		expect(call).toBe(2);
	});
});
