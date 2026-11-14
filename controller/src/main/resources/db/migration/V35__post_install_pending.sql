-- Servis iz predloška s postInstallom čija HTTPS ruta čeka uspješan postInstall (ServiceCreation). Red postoji od
-- stvaranja do uspjeha (ruta tada ulazi u git), a detail je zadnja greška postInstalla (bez tajni).
CREATE TABLE post_install_pending (
    service TEXT PRIMARY KEY,
    template TEXT NOT NULL,
    domain TEXT NOT NULL,
    container TEXT NOT NULL,
    port INTEGER NOT NULL,
    detail TEXT,
    created_at TEXT NOT NULL
);
