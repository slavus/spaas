package net.slavus.spaas;

/** Imageovi koje spaas sam gradi; tag je fiksan i dijele ga build imagea i generirane skripte. */
public final class SpaasImages {

    /** Kontejner na nodeu (scheduler, skripte backupa, pomoćni sqlite3). */
    public static final String NODE = "spaas/node:0.5.0";

    /**
     * sha256 build konteksta {@code images/node} za koji vrijedi {@link #NODE} (provjerava ga SpaasImagesTest).
     * Nodeovi grade image samo kad taga nema, pa svaka izmjena u {@code images/node} traži novi tag i novi hash.
     */
    public static final String NODE_CONTEXT_SHA256 =
            "85aac676978231ecfad8d9d7bdf43f73f4021faf1ca1d22ed0bf8c3193b9c0e0";

    /**
     * Caddy na edgeu s DNS pluginom i L4 modulom ({@code images/caddy}). Bez taga ({@code spaas/caddy}) je image
     * prije plana 5, bez modula {@code layer4}; nadogradnja Caddyja ({@code caddy.CaddyImageUpgrade}) ga gradi na
     * edgeu i prebacuje compose na ovaj tag.
     */
    public static final String CADDY = "spaas/caddy:0.5.0";

    /** sha256 build konteksta {@code images/caddy} za koji vrijedi {@link #CADDY} (provjerava ga SpaasImagesTest). */
    public static final String CADDY_CONTEXT_SHA256 =
            "fda66255df57dbf19e041abad07a3d4f81f8173f0407ee0097d915c59a4a1904";

    private SpaasImages() {}
}
