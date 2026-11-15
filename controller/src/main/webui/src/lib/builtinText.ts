import { t } from './i18n/t';

/** Zadani opisi ugrađenih profila kako ih poslužitelj šalje (`resources/profiles/*.yml`); takvi se prikazuju iz kataloga. */
export const BUILTIN_PROFILE_DESCRIPTIONS: Record<string, string> = {
	base: 'Obavezna osnova svakog noda (Docker, ojačani sshd, fail2ban, vatrozid, sistemske postavke)',
	db: 'Baze podataka (transparent hugepages never, dirty ratio, noatime za mapu servisa)',
	edge: 'Gateway s Caddyjem (80/tcp, 443/tcp, 443/udp i međuspremnici za HTTP/3)',
	small: 'Mali node, 16 G RAM-a ili manje (zram 50%, journald 200M, manje paralelnih preuzimanja)',
	tools: 'Alati za administratora (fish, htop, btop, ncdu, tmux, ripgrep...), MOTD i fish skraćenice'
};

/** Zadani opisi iz starijih verzija (profil u repou klastera postavljenog prije preimenovanja edge → gateway). */
const LEGACY_PROFILE_DESCRIPTIONS: Record<string, string> = {
	edge: 'Edge node s Caddyjem (80/tcp, 443/tcp, 443/udp i međuspremnici za HTTP/3)'
};

/** Zadani opisi ugrađenih predložaka (`resources/templates/<id>/template.yml`). */
export const BUILTIN_TEMPLATE_DESCRIPTIONS: Record<string, string> = {
	garage: 'S3 za interne potrebe, malo resursa'
};

/** Opis profila za prikaz: ugrađeni s nepromijenjenim opisom kroz katalog (`profili.opisi.<id>`), ostali kako su zapisani. */
export function profileDescription(id: string, description: string | null | undefined): string {
	if (description == null) return '';
	return BUILTIN_PROFILE_DESCRIPTIONS[id] === description || LEGACY_PROFILE_DESCRIPTIONS[id] === description
		? t(`profili.opisi.${id}`)
		: description;
}

/** Opis predloška za prikaz: ugrađeni s nepromijenjenim opisom kroz katalog (`novi.opisiPredlozaka.<id>`). */
export function templateDescription(id: string, description: string | null | undefined): string {
	if (description == null) return '';
	return BUILTIN_TEMPLATE_DESCRIPTIONS[id] === description ? t(`novi.opisiPredlozaka.${id}`) : description;
}
