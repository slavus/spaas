package net.slavus.spaas;

/** Imageovi koje spaas sam gradi; tag je fiksan i dijele ga build imagea i generirane skripte. */
public final class SpaasImages {

    /** Kontejner na nodeu (scheduler, skripte backupa, pomoćni sqlite3). */
    public static final String NODE = "spaas/node:0.6.0";

    /**
     * sha256 build konteksta {@code images/node} za koji vrijedi {@link #NODE} (provjerava ga SpaasImagesTest).
     * Nodeovi grade image samo kad taga nema, pa svaka izmjena u {@code images/node} traži novi tag i novi hash.
     */
    public static final String NODE_CONTEXT_SHA256 =
            "c919f636104cb54927a4ca765ab8900b24f96e1e486fcb3b3fe1bdc4b4f06d74";

    /**
     * Caddy na edgeu s DNS pluginom i L4 modulom ({@code images/caddy}). Bez taga ({@code spaas/caddy}) je image
     * prije plana 5, bez modula {@code layer4}; nadogradnja Caddyja ({@code caddy.CaddyImageUpgrade}) ga gradi na
     * edgeu i prebacuje compose na ovaj tag.
     */
    public static final String CADDY = "spaas/caddy:0.6.0";

    /** sha256 build konteksta {@code images/caddy} za koji vrijedi {@link #CADDY} (provjerava ga SpaasImagesTest). */
    public static final String CADDY_CONTEXT_SHA256 =
            "0f3b58c99e5ee1cd43050bb3502b349a83ddfffd46db2773a28a8ae1fb470a55";

    private SpaasImages() {}
}
