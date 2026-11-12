-- Petominutne tablice čuvaju 90 dana: indeks po ts udvostručio bi njihovu veličinu. Brisanje starih redaka i upiti
-- idu po seriji kroz primarni ključ (sid, ts), pa indeks po ts nije potreban. Sirove tablice ga zadržavaju (rollup
-- čita odsječak po ts preko svih serija).
DROP INDEX IF EXISTS node_5m_ts;
DROP INDEX IF EXISTS ctr_5m_ts;
DROP INDEX IF EXISTS host_5m_ts;
