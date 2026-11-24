-- =====================================================================
-- V17 : retrait de l'atelier (ordres de travail sur les véhicules, ajouté en V14 / V15).
-- Il était destiné à LTStation, où il devient une autre fonction (numéro d'ordre de travail lié aux cartes
-- carburant et aux équipements). Les commandes Zen Mobility (delivery_order) ne sont pas concernées.
-- Le journal (operation_log, immuable) garde les anciennes entrées ORDRE_TRAVAIL comme historique.
-- =====================================================================

DROP TABLE work_order_line;
DROP TABLE work_order;
DROP TABLE vehicle;
DROP SEQUENCE ref_work_order_seq;

DELETE FROM role_right WHERE right_code = 'ATELIER';
DELETE FROM app_right WHERE code = 'ATELIER';

DELETE FROM notification WHERE kind = 'ORDRE_TRAVAIL';
DELETE FROM notification_rule WHERE kind = 'ORDRE_TRAVAIL';

-- anciennes ventes « atelier » (s'il y en a) : ventes boutique
UPDATE sale SET kind = 'BOUTIQUE' WHERE kind = 'ATELIER';
UPDATE sale SET channel = 'BOUTIQUE' WHERE channel = 'ATELIER';
ALTER TABLE sale DROP CONSTRAINT sale_kind_check;
ALTER TABLE sale ADD CONSTRAINT sale_kind_check CHECK (kind IN ('CARBURANT', 'BOUTIQUE', 'CARTE', 'ECHANGE_GAZ'));
ALTER TABLE sale DROP CONSTRAINT sale_channel_check;
ALTER TABLE sale ADD CONSTRAINT sale_channel_check CHECK (channel IN ('POMPE', 'BOUTIQUE', 'DISTRIBUTEUR_GAZ', 'PDV', 'LIVRAISON'));

-- main-d'œuvre (catégorie SERVICE) : supprimée, ou seulement désactivée si d'anciennes ventes la citent encore
DO $$
DECLARE
    pid bigint := (SELECT id FROM product WHERE code = 'MAIN_OEUVRE');
BEGIN
    IF pid IS NOT NULL THEN
        DELETE FROM pdv_product WHERE product_id = pid;
        DELETE FROM price_change WHERE product_id = pid;
        DELETE FROM product_price WHERE product_id = pid;
        BEGIN
            DELETE FROM product WHERE id = pid;
        EXCEPTION WHEN foreign_key_violation THEN
            UPDATE product SET active = false WHERE id = pid;
        END;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM product WHERE category = 'SERVICE') THEN
        ALTER TABLE product DROP CONSTRAINT product_category_check;
        ALTER TABLE product ADD CONSTRAINT product_category_check
            CHECK (category IN ('CARBURANT', 'LUBRIFIANT', 'GAZ', 'ACCESSOIRE', 'CARTE'));
    END IF;
END $$;
