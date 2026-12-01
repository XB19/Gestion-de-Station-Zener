-- =====================================================================
-- V18 : application station (1er décembre 2026).
-- Chaque station peut avoir sa propre application : le même serveur lancé en « mode station »
-- (APP_MODE=station) avec sa propre base, qui fonctionne sans connexion et se synchronise avec
-- l'application centrale. L'accès est donné par une licence (clé) émise depuis l'application
-- centrale, qui choisit aussi les modules ouverts à la station.
--
-- Synchronisation : chaque table a un propriétaire (central, station ou les deux). Les changements
-- sont relevés par un déclencheur (sync_capture) dans sync_change, puis envoyés ligne par ligne
-- avec le même identifiant des deux côtés : les lignes créées par une station prennent leurs
-- identifiants dans une plage réservée à sa licence (licence × 10^12), sans collision possible.
-- Les déclencheurs sont posés au démarrage selon le mode (voir SyncSchema).
-- =====================================================================

CREATE TABLE station_licence (
    id            bigserial PRIMARY KEY,
    station_id    bigint NOT NULL REFERENCES station (id),
    key_hash      text NOT NULL UNIQUE,              -- SHA-256 de la clé (la clé n'est affichée qu'une fois)
    key_prefix    text NOT NULL,                     -- début de la clé, pour la reconnaître
    modules       text[] NOT NULL DEFAULT '{}',      -- modules facultatifs ouverts (voir Modules)
    status        text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'SUSPENDUE', 'REVOQUEE')),
    status_reason text,
    valid_until   date NOT NULL,
    note          text,
    issued_by     bigint REFERENCES employee (id),
    issued_at     timestamptz NOT NULL DEFAULT now(),
    activated_at  timestamptz,                       -- première installation terminée : la station gère ses données
    last_seen_at  timestamptz,                       -- dernier contact de l'application station
    last_push_at  timestamptz,
    last_pull_at  timestamptz,
    app_version   text,
    node_ip       text,
    pending_up    int,                               -- opérations en attente d'envoi, selon la station
    received      bigint NOT NULL DEFAULT 0          -- changements reçus de la station
);
CREATE UNIQUE INDEX station_licence_one ON station_licence (station_id) WHERE status <> 'REVOQUEE';

-- journal des changements à synchroniser (alimenté par sync_capture)
CREATE TABLE sync_change (
    seq        bigserial PRIMARY KEY,
    tbl        text NOT NULL,
    pk         jsonb NOT NULL,
    op         text NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    attempts   int NOT NULL DEFAULT 0,               -- côté station : envois refusés par le central
    last_error text
);
CREATE INDEX sync_change_row ON sync_change (tbl, pk);

-- changements refusés (licence côté central, NULL côté station)
CREATE TABLE sync_error (
    id         bigserial PRIMARY KEY,
    licence_id bigint REFERENCES station_licence (id),
    direction  text NOT NULL CHECK (direction IN ('MONTANT', 'DESCENDANT')),
    tbl        text,
    pk         jsonb,
    message    text NOT NULL,
    at         timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX sync_error_licence ON sync_error (licence_id, at DESC);

-- paiement par carte fait depuis une application station : le débit est fait au central (en ligne),
-- la vente arrive ensuite par la synchronisation et lui est rattachée par son identifiant
ALTER TABLE card_movement ADD COLUMN sale_uuid uuid;
CREATE UNIQUE INDEX card_movement_sale_uuid ON card_movement (sale_uuid) WHERE sale_uuid IS NOT NULL;

CREATE OR REPLACE FUNCTION sync_capture() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    r jsonb;
    k jsonb := '{}'::jsonb;
    c text;
BEGIN
    -- lignes reçues de l'autre côté : pas de renvoi
    IF coalesce(current_setting('app.sync_apply', true), '') = 'on' THEN
        RETURN NULL;
    END IF;
    IF TG_OP = 'UPDATE' AND NEW IS NOT DISTINCT FROM OLD THEN
        RETURN NULL;
    END IF;
    IF TG_OP = 'DELETE' THEN
        r := to_jsonb(OLD);
    ELSE
        r := to_jsonb(NEW);
    END IF;
    FOREACH c IN ARRAY TG_ARGV LOOP
        k := k || jsonb_build_object(c, r -> c);
    END LOOP;
    INSERT INTO sync_change (tbl, pk, op) VALUES (TG_TABLE_NAME, k, TG_OP);
    RETURN NULL;
END $$;
