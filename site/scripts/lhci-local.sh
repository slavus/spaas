#!/usr/bin/env bash
# Lighthouse CI nad izgrađenim dist/ (astro preview) za stranice iz lighthouserc.json, mobile pa desktop.
# Tri runa po stranici; medijan: performance ≥ 0.95 (dijeljeni runneri variraju), ostale kategorije ≥ 0.98. Chromium: CHROME_PATH, inače Chromium iz Playwrighta (npx playwright install chromium).
# Pretpostavlja `npm run build`. Isto pokreće .github/workflows/site.yml.
set -euo pipefail
cd "$(dirname "$0")/.."
# @lhci/cli je zakucana devDependency (package-lock.json); npm ci je instalira
LHCI=node_modules/.bin/lhci
[[ -x $LHCI ]] || { echo "nema $LHCI: prvo npm ci" >&2; exit 1; }
if [[ -z "${CHROME_PATH:-}" ]]; then
	CHROME_PATH="$(node -e "console.log(require('playwright').chromium.executablePath())")"
	export CHROME_PATH
fi
[[ -x "$CHROME_PATH" ]] || { echo "nema Chromiuma na $CHROME_PATH (npx playwright install chromium)" >&2; exit 1; }
[[ -f dist/index.html ]] || { echo "nema dist/: prvo npm run build" >&2; exit 1; }
rc=0
for mode in mobile desktop; do
	echo "== Lighthouse: $mode"
	# settings on the command line replace the whole settings object of lighthouserc.json, so chromeFlags (no-sandbox:
	# the GitHub runner has no usable Chromium sandbox) are repeated with the desktop preset
	flags="$(node -e 'console.log(require("./lighthouserc.json").ci.collect.settings.chromeFlags)')"
	extra=()
	[[ $mode == desktop ]] && extra=(--collect.settings.preset=desktop "--collect.settings.chromeFlags=$flags")
	# one retry when Chromium fails to start
	"$LHCI" collect --config=lighthouserc.json --collect.chromePath="$CHROME_PATH" "${extra[@]}" ||
		"$LHCI" collect --config=lighthouserc.json --collect.chromePath="$CHROME_PATH" "${extra[@]}" || rc=1
	"$LHCI" assert --config=lighthouserc.json || rc=1
	"$LHCI" upload --config=lighthouserc.json --upload.outputDir=".lighthouseci/reports-$mode" || rc=1
	node -e '
		const fs = require("fs"), d = ".lighthouseci/reports-" + process.argv[1];
		const m = JSON.parse(fs.readFileSync(d + "/manifest.json", "utf8"));
		// tri runa po stranici; ispisuje se reprezentativni (medijan), isti koji ocjenjuje assert
		for (const r of m.filter((r) => r.isRepresentativeRun)) console.log(process.argv[1].padEnd(8), new URL(r.url).pathname.padEnd(34),
			Object.entries(r.summary).map(([k, v]) => k + "=" + v.toFixed(2)).join(" "));
	' "$mode" || rc=1
done
exit $rc
