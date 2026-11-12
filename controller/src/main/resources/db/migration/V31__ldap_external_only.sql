-- Interni LDAP (ldap.service, mreža spaas-ldap) više nije dio proizvoda: zapamćeni cilj mreže i otisak adrese
-- (novi oblik bez internog servisa) se brišu, a otisak se zapisuje iznova pri pokretanju, bez opoziva sesija.
DELETE FROM auth_flag WHERE name IN ('ldap-service', 'ldap-endpoint');
