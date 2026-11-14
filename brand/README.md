# spaas brand

The mark is the cluster as the GUI draws it: an orange edge in the middle, three nodes around it,
joined over WireGuard. The wordmark is `spaas` in Barlow Condensed 700 with `SIMPLE PAAS` in
JetBrains Mono. All text is converted to paths, so no font has to be installed.

## Files

| File | Use |
| --- | --- |
| `logo/mark.svg`, `logo/mark-dark.svg` | Mark alone, for light and dark backgrounds |
| `logo/mark-mono-black.svg`, `logo/mark-mono-white.svg` | One colour: print, stamps, embossing |
| `logo/horizontal.svg`, `logo/horizontal-dark.svg` | Default lockup: headers, README, slides |
| `logo/stacked.svg`, `logo/stacked-dark.svg` | Square spaces: social avatars, posters |
| `favicon/favicon.svg` | Favicon drawn on a 16 px grid, no lines |
| `favicon/app-icon.svg` | Mark on a dark tile, 48 px and up |
| `export/png/icon-{16,32,48,180,192,512}.png`, `export/favicon.ico` | Generated, committed |

Everything in `logo/`, `favicon/` and `export/` is generated. Edit `scripts/export.mjs`, then:

```sh
(cd ../controller/src/main/webui && npm ci)   # fonts come from @fontsource
npm ci && npm run export && npm test
```

Check `preview.html` / `preview.png` after every change.

## Rules

- **Clear space:** keep at least the width of one node square (12 units of the 64 unit mark,
  about 1/5 of the mark height) free on every side.
- **Minimum size:** mark 16 px, use `favicon.svg` below 24 px. Horizontal lockup 24 px high,
  stacked lockup 64 px high. Below that, use the mark alone.
- **Colours:** only from the GUI palette. Light: ink `#1b232d`, muted `#66717e`. Dark: `#d5dee7`
  and `#7d8fa3` on `#16202b`. The edge is always orange `#ff5b1f`, except in the mono versions.
- **Backgrounds:** light versions on `#fbfcfd`, `#dde1e5` or `#e8ebee`; dark versions on
  `#16202b` or `#1b232d`. On photos or busy surfaces use the mono versions.

## Don't

- recolour the nodes or turn the edge any colour other than orange
- add gradients, shadows, outlines, glow or blur
- rotate, stretch or rearrange the nodes
- set `spaas` in another font, capitalise it or change the spacing in the lockups
- put the mark inside a circle or another shape (the app icon tile is the only container)
