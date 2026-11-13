# Translations

The GUI is available in 12 languages: Croatian (`hr`), English (`en`), Chinese (`zh`), Hindi (`hi`), Spanish (`es`),
French (`fr`), Arabic (`ar`, right to left), Portuguese (`pt`), Russian (`ru`), German (`de`), Japanese (`ja`) and
Italian (`it`). Croatian and English are written by hand. The other ten are **machine translations** and are marked
**beta** in the language menus until a native speaker reviews them. Corrections are very welcome.

Messages from the server (validation, job steps, notifications) stay in Croatian. The GUI translates every known
error `code` (`greska.kod.<CODE>`) and shows the server's text as a detail.

## Where the texts are

- Catalogues: `controller/src/main/webui/src/lib/i18n/<lang>.json`, one per language, all with the same key tree as
  `hr.json`.
- Languages: `controller/src/main/webui/src/lib/i18n/languages.ts` (code, native name, `Intl` locale, direction and
  the `beta` flag). The server list is `Languages.SUPPORTED` in the controller and must match.

The language is chosen, in this order: the user's choice (stored on the server, user menu), the last choice in this
browser (login page), the browser language if supported, the cluster's default language (Settings → Cluster), `hr`.

## Fixing a machine translation

1. Find the key: search for the English text in `en.json`, then edit the same key in `<lang>.json`.
2. Keep placeholders exactly as they are: `{n}`, `{ime}`, `{poruka}` … (names are Croatian and must not be
   translated).
3. Plurals use CLDR categories through `Intl.PluralRules`: the key without suffix is the `other` form, and
   `_zero`, `_one`, `_two`, `_few` and `_many` are added as the language needs. For example Russian needs
   `_one`, `_few` and `_many`, Japanese none.
4. Check the catalogues:

   ```sh
   npm --prefix controller/src/main/webui run i18n:missing
   npm --prefix controller/src/main/webui test -- src/lib/i18n
   ```

   `i18n:missing` lists missing and extra keys per language (including the plural forms each language needs) and exits
   with 1 if anything is wrong. The tests also check that placeholders match `hr.json`.
5. When a native speaker has reviewed a whole language, set `beta: false` for it in `languages.ts`.

## Adding a key

A new text needs a key in **all 12 catalogues**: write `hr` and `en` by hand and translate the others (they stay
beta). Components must not contain hard-coded text; `noHardcodedText.test.ts` checks that.

## Formats

Dates, numbers and relative times go through `Intl` with the language's locale. Arabic uses `ar-u-nu-latn` (Latin
digits), because IP addresses, ports and logs are Latin anyway.
