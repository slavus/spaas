import qrcode from 'qrcode-generator';

/** QR kod kao SVG staza (bez `{@html}`): `size` je broj modula s rubom, `path` crta tamne module. */
export interface QrPath {
	size: number;
	path: string;
}

/** QR za `otpauth://` URI upisa TOTP-a; razina ispravke M, rub od 2 modula. */
export function qrPath(text: string, margin = 2): QrPath {
	const qr = qrcode(0, 'M');
	qr.addData(text);
	qr.make();
	const n = qr.getModuleCount();
	let path = '';
	for (let r = 0; r < n; r++) {
		for (let c = 0; c < n; c++) {
			if (qr.isDark(r, c)) path += `M${c + margin} ${r + margin}h1v1h-1z`;
		}
	}
	return { size: n + 2 * margin, path };
}
