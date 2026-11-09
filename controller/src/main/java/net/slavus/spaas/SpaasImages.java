package net.slavus.spaas;

/** Imageovi koje spaas sam gradi; tag je fiksan i dijele ga build imagea i generirane skripte. */
public final class SpaasImages {

    /** Kontejner na nodeu (scheduler, skripte backupa, pomoćni sqlite3). */
    public static final String NODE = "spaas/node:0.4.0";

    /**
     * sha256 build konteksta {@code images/node} za koji vrijedi {@link #NODE} (provjerava ga SpaasImagesTest).
     * Nodeovi grade image samo kad taga nema, pa svaka izmjena u {@code images/node} traži novi tag i novi hash.
     */
    public static final String NODE_CONTEXT_SHA256 =
            "ace2a5fe4c1ac6c646aebb7392a598282142dd50ce799a4bf8ef607aba0c8d7b";

    private SpaasImages() {}
}
