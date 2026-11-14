declare namespace App {
	interface Locals {
		/** SEO podaci vlastitih stranica za Head/SeoHead. */
		seo?: { title?: string; image?: string; jsonLd?: object[] };
	}
}
