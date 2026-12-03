-- =====================================================================
-- V19 : API partenaire pour ZenFamili (application client du groupe, 3 décembre 2026).
-- Les ZenCards restent ici : ZenFamili lit les cartes liées à ses comptes, vérifie le PIN, débite (achats,
-- commandes, paiements par QR), rembourse, recharge (mobile money) et attribue les cartes commandées.
-- Les opérations faites pour ZenFamili ont pour opérateur ce compte technique (inactif : aucune connexion).
-- =====================================================================

INSERT INTO employee (matricule, first_name, last_name, email, role_code, active)
VALUES ('SYS-ZENFAMILI', 'ZenFamili', 'Application', NULL, 'COMPTABLE', false)
ON CONFLICT (matricule) DO NOTHING;
