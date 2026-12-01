package tg.zener.station.sync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import tg.zener.station.common.Db;

/**
 * Tables synchronisées entre l'application centrale et les applications station, dans l'ordre
 * d'installation (parents avant enfants). Chaque table a un propriétaire :
 * <ul>
 *   <li>CENTRAL : référentiel du réseau, descend vers les stations (produits, prix, paramètres…) ;</li>
 *   <li>STATION : activité de la station, monte vers le central (ventes, postes, stocks, cuves, rapports…) ;</li>
 *   <li>BOTH : modifiable des deux côtés, la dernière modification l'emporte (employés, commandes fournisseurs),
 *       ou colonnes partagées (station : identité au central, exploitation à la station).</li>
 * </ul>
 * Le périmètre (scope) d'une station est une condition SQL sur l'alias « t », avec :s = identifiant de la station.
 * Cartes, titulaires, recharges, validations et points de vente restent au central : l'application station
 * y accède en ligne seulement.
 */
@Component
public class SyncTables {

    public enum Owner { CENTRAL, STATION, BOTH }

    /**
     * @param downCols      colonnes mises à jour depuis le central (null : toutes)
     * @param upCols        colonnes mises à jour depuis la station (null : toutes)
     * @param never         colonnes propres à chaque côté, jamais copiées
     * @param nullOnStation références à des tables du central seulement (cartes) : vides côté station
     * @param centralKeeps  colonnes que la station ne peut pas écraser au central
     * @param deferred      références circulaires posées après l'installation
     */
    public record Spec(String name, Owner owner, String scope, String upScope, Set<String> downCols, Set<String> upCols,
                       Set<String> never, Set<String> nullOnStation, Set<String> centralKeeps, Set<String> deferred,
                       boolean insertOnly) {

        public boolean down() {
            return owner != Owner.STATION;
        }

        public boolean up() {
            return owner != Owner.CENTRAL;
        }

        public String upScopeOrScope() {
            return upScope == null ? scope : upScope;
        }
    }

    public record Meta(List<String> columns, List<String> pk) {}

    private static final String STATION = "t.station_id = :s";

    public static final List<Spec> SPECS = List.of(
            central("client", "t.id = (SELECT client_id FROM station WHERE id = :s)"),
            new Spec("station", Owner.BOTH, "t.id = :s", null,
                    Set.of("code", "name", "short_name", "type", "kind", "client_id", "country", "zone", "address", "latitude", "longitude",
                            "opened_on", "active", "api_key_hash", "created_at"),
                    Set.of("mode", "auto_switch", "mode_override_until", "hub_ports", "reader_port", "reader_connected", "serial_port",
                            "serial_baud", "manager_id"),
                    Set.of("last_seen_at", "last_status"), Set.of(), Set.of(), Set.of("manager_id"), false),
            new Spec("employee", Owner.BOTH, "(t.station_id = :s OR t.station_id IS NULL)", STATION, null, null,
                    Set.of(), Set.of(), Set.of(), Set.of("created_by"), false),
            central("role_right", "true"),
            central("notification_rule", "true"),
            central("setting", "t.key NOT LIKE 'demo.%' AND t.key NOT LIKE 'node.%' AND t.key NOT LIKE 'email.summary_last%'"),
            central("public_holiday", "true"),
            central("product", "true"),
            central("product_price", "true"),
            central("supplier", "true"),
            central("station_concession", STATION),
            station("shift_config", STATION),
            station("station_mode_window", STATION),
            station("pump", STATION),
            station("tank", STATION),
            new Spec("supplier_order", Owner.BOTH, STATION, null, null, null, Set.of(), Set.of(), Set.of(), Set.of(), false),
            station("employee_shift", STATION),
            station("shift_remittance", "t.shift_id IN (SELECT id FROM employee_shift WHERE station_id = :s)"),
            new Spec("sale", Owner.STATION, "t.station_id = :s AND t.pdv_id IS NULL", null, null, null,
                    Set.of(), Set.of("card_id"), Set.of("card_id"), Set.of(), false),
            new Spec("sale_line", Owner.STATION, "t.sale_id IN (SELECT id FROM sale WHERE station_id = :s AND pdv_id IS NULL)", null,
                    null, null, Set.of(), Set.of("card_id"), Set.of("card_id"), Set.of(), false),
            station("stock_level", STATION),
            station("stock_movement", STATION),
            station("stock_alert", STATION),
            station("stock_count", STATION),
            station("gas_bottle_stock", STATION),
            station("purchase", STATION),
            station("purchase_line", "t.purchase_id IN (SELECT id FROM purchase WHERE station_id = :s)"),
            station("tank_reading", STATION),
            station("tank_delivery", STATION),
            station("tank_alarm", STATION),
            station("pump_report", STATION),
            station("daily_report", STATION),
            station("mode_change", STATION),
            new Spec("operation_log", Owner.STATION, STATION, null, null, null, Set.of(), Set.of(), Set.of(), Set.of(), true));

    private static Spec central(String name, String scope) {
        return new Spec(name, Owner.CENTRAL, scope, null, null, null, Set.of(), Set.of(), Set.of(), Set.of(), false);
    }

    private static Spec station(String name, String scope) {
        return new Spec(name, Owner.STATION, scope, null, null, null, Set.of(), Set.of(), Set.of(), Set.of(), false);
    }

    private final Db db;
    private final Map<String, Meta> meta = new ConcurrentHashMap<>();

    public SyncTables(Db db) {
        this.db = db;
    }

    public static Optional<Spec> spec(String name) {
        return SPECS.stream().filter(s -> s.name().equals(name)).findFirst();
    }

    public static Spec require(String name) {
        return spec(name).orElseThrow(() -> new IllegalArgumentException("Table non synchronisée : " + name));
    }

    /** Colonnes (dans l'ordre de la table) et clé primaire, lues dans le catalogue PostgreSQL. */
    public Meta meta(String table) {
        return meta.computeIfAbsent(table, t -> {
            List<String> cols = db.list("""
                    \sSELECT column_name FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = :t ORDER BY ordinal_position""", Db.p("t", t))
                    .stream().map(r -> (String) r.get("columnName")).toList();
            List<String> pk = db.list("""
                    \sSELECT a.attname FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = ANY(i.indkey)
                    WHERE i.indrelid = CAST(:t AS regclass) AND i.indisprimary ORDER BY array_position(i.indkey, a.attnum)""", Db.p("t", t))
                    .stream().map(r -> (String) r.get("attname")).toList();
            if (cols.isEmpty() || pk.isEmpty()) {
                throw new IllegalStateException("Table introuvable ou sans clé primaire : " + t);
            }
            return new Meta(cols, pk);
        });
    }

    public static String q(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    public static String cols(List<String> c, String alias) {
        return c.stream().map(x -> (alias == null ? "" : alias + ".") + q(x)).collect(Collectors.joining(", "));
    }

    /** Condition « clé primaire de t = clé donnée en JSON (:k) ». */
    public String pkMatch(String table, String alias) {
        List<String> pk = meta(table).pk();
        return " (" + cols(pk, alias) + ") = (SELECT " + cols(pk, "k") + " FROM jsonb_populate_record(NULL::" + q(table)
                + ", CAST(:k AS jsonb)) k)";
    }

    /** Clé primaire d'une ligne JSON (pour les tables à clé simple numérique : id). */
    public static boolean numericId(Meta m) {
        return m.pk().size() == 1 && m.pk().get(0).equals("id");
    }

    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Spec s : SPECS) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("table", s.name());
            r.put("owner", s.owner().name());
            out.add(r);
        }
        return out;
    }
}
