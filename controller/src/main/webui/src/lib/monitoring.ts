/**
 * Polje uz koje stoji greška `NOTIFY_TARGET_NOT_ALLOWED` (kontroler je vraća bez polja): poruka o SMTP-u ili s
 * hostom e-pošte ide uz e-poštu, poruka o webhooku ili s njegovim hostom uz URL webhooka. Nepoznato ide uz e-poštu
 * kad je uključena (kontroler je provjerava prvu), inače uz webhook.
 */
export function targetField(
	message: string,
	emailHost: string | null,
	webhook: string | null
): 'email' | 'webhook' {
	const m = message.toLowerCase();
	if (m.includes('smtp')) return 'email';
	if (m.includes('webhook')) return 'webhook';
	const host = emailHost?.trim().toLowerCase();
	if (host && m.includes(host)) return 'email';
	const wh = hostOf(webhook);
	if (wh && m.includes(wh)) return 'webhook';
	return emailHost ? 'email' : 'webhook';
}

function hostOf(urlOrHost: string | null): string | null {
	if (!urlOrHost) return null;
	try {
		return new URL(urlOrHost).hostname.toLowerCase();
	} catch {
		return urlOrHost.trim().toLowerCase() || null;
	}
}
