// Jedini izvor konstanti stranice (koriste ih komponente i stranice; Taskovi 5–8).
export const SITE_URL = 'https://slavus.github.io';
export const BASE = '/spaas';
/** Apsolutni URL korijena stranice, sa završnom kosom crtom. */
export const SITE_ROOT = `${SITE_URL}${BASE}/`;
export const NAME = 'spaas';
export const LABEL = 'simple PaaS';
export const INSTALL_CMD = 'curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh';
export const TAGLINE = "A cluster for people who'd rather not run a cluster.";
export const SUBTITLE = 'Compose in git. Running on servers you can afford.';
export const DESCRIPTION =
	'spaas is a simple PaaS: keep Docker Compose in git and run it on a few cheap Linux servers, with a web GUI, no Kubernetes.';
export const REPO_URL = 'https://github.com/slavus/spaas';
export const AUTHOR = '@slavus';
export const AUTHOR_URL = 'https://github.com/slavus';
export const LICENSE = 'Apache-2.0';
export const LICENSE_URL = 'https://www.apache.org/licenses/LICENSE-2.0';
/** Zadana slika za društvene mreže: social kartica 1200×630 (scripts/social-cards.mjs). */
export const DEFAULT_OG_IMAGE = 'og/default.png';

/** Putanja pod `base` (bez vodeće kose crte u argumentu). */
export const withBase = (path = '') => `${BASE}/${path.replace(/^\//, '')}`;
/** Apsolutni URL pod `base`. */
export const absUrl = (path = '') => new URL(path.replace(/^\//, ''), SITE_ROOT).href;
