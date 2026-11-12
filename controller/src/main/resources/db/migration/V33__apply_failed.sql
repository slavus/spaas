-- Servisi čija je zadnja primjena pala (ApplyStatus). Prije samo u memoriji, pa je pažnja apply-failed nakon
-- restarta kontrolera nestajala (i obavijesti su slale lažno „riješeno“). ts je epoch sekunde.
CREATE TABLE apply_failed (
    service TEXT PRIMARY KEY,
    ts INTEGER
);
