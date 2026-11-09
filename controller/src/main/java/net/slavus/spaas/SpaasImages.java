package net.slavus.spaas;

/** Imageovi koje spaas sam gradi; tag je fiksan i dijele ga build imagea i generirane skripte. */
public final class SpaasImages {

    /** Kontejner na nodeu (scheduler, skripte backupa, pomoćni sqlite3). */
    public static final String NODE = "spaas/node:0.3.1";

    /**
     * sha256 build konteksta {@code images/node} za koji vrijedi {@link #NODE} (provjerava ga SpaasImagesTest).
     * Nodeovi grade image samo kad taga nema, pa svaka izmjena u {@code images/node} traži novi tag i novi hash.
     */
    public static final String NODE_CONTEXT_SHA256 =
            "c9775c7359e3a71142e374101001ba63d73b7af65b090b291784f10e85999fd0";

    private SpaasImages() {}
}
