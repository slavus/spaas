// Kratki video za stranicu i README: na demo klasteru Northwind (dev/demo) servis api je u driftu; vraćamo ga na
// stanje iz gita i gledamo posao do kraja. Vlastiti headless Playwright snima WebM, ffmpeg ga skraćuje i sažima:
//   public/media/deploy.webm (VP9) i deploy.mp4 (H.264), bez zvuka, <= 20 s, < 1 MB, te public/media/deploy.gif (README, < 3 MB).
// Samo DEMO_URL http://127.0.0.1:18080 (assertDemoUrl). Mijenja stanje demo klastera (api više nije u driftu).
import { mkdirSync, rmSync, readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';
import { assertDemoUrl, DEMO_ORIGIN } from './screenshots.mjs';

const SITE = join(dirname(fileURLToPath(import.meta.url)), '..');
const OUT = join(SITE, 'public/media');
const W = 1280;
const H = 720;

function demoPassword() {
	if (process.env.DEMO_PASSWORD) return process.env.DEMO_PASSWORD;
	const creds = join(SITE, '../dev/demo/seed/credentials.txt');
	const m = existsSync(creds) && readFileSync(creds, 'utf8').match(/^demo (\S+)$/m);
	if (!m) throw new Error('nema lozinke demo računa: pokreni dev/demo/up.sh');
	return m[1];
}

const origin = assertDemoUrl(process.env.DEMO_URL ?? DEMO_ORIGIN);
const { chromium } = await import('playwright');
const tmp = join(SITE, 'node_modules/.cache/demo-video');
rmSync(tmp, { recursive: true, force: true });
mkdirSync(tmp, { recursive: true });
mkdirSync(OUT, { recursive: true });

const browser = await chromium.launch();
// prijava izvan snimke
const login = await browser.newContext();
await login.addInitScript(() => localStorage.setItem('spaas-lang', 'en'));
const lp = await login.newPage();
await lp.goto(origin + '/');
await lp.locator('#lu').fill('demo');
await lp.locator('#lp').fill(demoPassword());
await lp.locator('button[type=submit]').click();
await lp.waitForURL((u) => !u.pathname.startsWith('/login'));
const storageState = await login.storageState();
await login.close();

const ctx = await browser.newContext({
	viewport: { width: W, height: H },
	recordVideo: { dir: tmp, size: { width: W, height: H } },
	storageState,
	reducedMotion: 'reduce',
	timezoneId: 'Europe/Zagreb',
});
await ctx.route(/^(?!http:\/\/127\.0\.0\.1:18080\/)(?!data:|blob:)/, (r) => r.abort());
const page = await ctx.newPage();
const t0 = Date.now();
await page.goto(origin + '/');
await page.addStyleTag({ content: '[data-testid="gitst"] span { visibility: hidden !important; }' });
await page.locator('text=caddy on gateway').waitFor();
const startAt = (Date.now() - t0) / 1000;
await page.waitForTimeout(1200);
await page.locator('text=api.northwind.example').first().click();
await page.locator('text=The state on the node differs from git').first().waitFor();
await page.waitForTimeout(1500);
await page.locator('button:has-text("Overwrite with the git version")').first().click();
await page.waitForTimeout(600);
// potvrda
await page.waitForTimeout(1000);
await page.locator('button:has-text("Overwrite the state on the node")').first().click();
await page
	.locator('text=The state on the node differs from git')
	.first()
	.waitFor({ state: 'detached', timeout: 60000 });
await page.waitForTimeout(2500);
const endAt = (Date.now() - t0) / 1000;
const video = page.video();
await ctx.close();
await browser.close();
const raw = await video.path();

const dur = Math.min(20, endAt - startAt + 0.5).toFixed(2);
const ss = Math.max(0, startAt - 0.3).toFixed(2);
execFileSync('ffmpeg', ['-y', '-loglevel', 'error', '-ss', ss, '-i', raw, '-t', dur, '-an', '-c:v', 'libvpx-vp9',
	'-b:v', '0', '-crf', '40', '-row-mt', '1', '-deadline', 'good', join(OUT, 'deploy.webm')]);
// MP4 (H.264) kao drugi <source> za preglednike bez WebM-a (Safari < 17)
execFileSync('ffmpeg', ['-y', '-loglevel', 'error', '-ss', ss, '-i', raw, '-t', dur, '-an', '-c:v', 'libx264',
	'-preset', 'slow', '-crf', '30', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', join(OUT, 'deploy.mp4')]);
execFileSync('ffmpeg', ['-y', '-loglevel', 'error', '-ss', ss, '-i', raw, '-t', dur, '-vf',
	'fps=8,scale=800:-1:flags=lanczos,split[a][b];[a]palettegen=max_colors=48[p];[b][p]paletteuse=dither=none',
	join(OUT, 'deploy.gif')]);
rmSync(tmp, { recursive: true, force: true });
console.log(`deploy.webm, deploy.mp4 i deploy.gif: ${dur} s (${readdirSync(OUT).join(', ')})`);
