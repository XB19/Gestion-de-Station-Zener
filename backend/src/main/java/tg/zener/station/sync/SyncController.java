package tg.zener.station.sync;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tg.zener.station.cards.CardService;
import tg.zener.station.cards.ClubService;
import tg.zener.station.common.ApiException;
import tg.zener.station.common.Db;
import tg.zener.station.common.LiveFeed;
import tg.zener.station.common.RequestInfo;
import tg.zener.station.journal.JournalController;
import tg.zener.station.node.NodeConfig;
import tg.zener.station.sales.SaleService;

/**
 * Échanges entre une application station et le central, authentifiés par la licence
 * (en-têtes X-Station-Code et X-Licence-Key) :
 * <ul>
 *   <li>hello : état de la licence, modules, curseur, plage d'identifiants ;</li>
 *   <li>snapshot : installation (toutes les lignes du périmètre de la station, table par table) ;</li>
 *   <li>changes : changements du central depuis un curseur (descente) ;</li>
 *   <li>push : changements de la station (montée) ;</li>
 *   <li>card-charge / card-authorize : paiement par carte, en ligne seulement (les cartes restent au central).</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/sync")
public class SyncController {

    private final Db db;
    private final StationLicences licences;
    private final SyncTables tables;
    private final SyncApplier applier;
    private final CardService cards;
    private final ClubService club;
    private final SaleService sales;
    private final LiveFeed live;
    private final NodeConfig node;
    private final ZoneId zone;

    public SyncController(Db db, StationLicences licences, SyncTables tables, SyncApplier applier, CardService cards,
                          @org.springframework.context.annotation.Lazy ClubService club, SaleService sales, LiveFeed live, NodeConfig node,
                          @Value("${app.timezone}") String zone) {
        this.db = db;
        this.licences = licences;
        this.tables = tables;
        this.applier = applier;
        this.cards = cards;
        this.club = club;
        this.sales = sales;
        this.live = live;
        this.node = node;
        this.zone = ZoneId.of(zone);
    }

    private Map<String, Object> licence(String code, String key, boolean usable) {
        if (node.isStation()) {
            throw ApiException.forbidden("Synchronisation : à adresser au serveur central");
        }
        return licences.authenticate(code, key, usable);
    }

    private static long id(Map<String, Object> m, String k) {
        return ((Number) m.get(k)).longValue();
    }

    public record Hello(String version, Integer pending, Boolean bootstrapped) {}

    @PostMapping("/hello")
    public Map<String, Object> hello(@RequestHeader(value = "X-Station-Code", required = false) String code,
                                     @RequestHeader(value = "X-Licence-Key", required = false) String key,
                                     @RequestBody(required = false) Hello h) {
        Map<String, Object> l = licence(code, key, false);
        long licenceId = id(l, "id");
        long stationId = id(l, "stationId");
        db.update("""
                \sUPDATE station_licence SET last_seen_at = now(), app_version = COALESCE(:v, app_version), node_ip = :ip,
                       pending_up = :p, activated_at = CASE WHEN :b AND activated_at IS NULL THEN now() ELSE activated_at END
                WHERE id = :id""",
                Db.p("id", licenceId, "v", h == null ? null : h.version(), "ip", RequestInfo.ip(), "p", h == null ? null : h.pending(),
                        "b", h != null && Boolean.TRUE.equals(h.bootstrapped())));
        db.update("UPDATE station SET last_seen_at = now() WHERE id = :s", Db.p("s", stationId));
        Map<String, Object> lic = new LinkedHashMap<>();
        lic.put("id", licenceId);
        lic.put("status", l.get("status"));
        lic.put("validUntil", l.get("validUntil"));
        lic.put("expired", l.get("expired"));
        lic.put("modules", StationLicences.modules(l));
        lic.put("statusReason", db.value("SELECT status_reason FROM station_licence WHERE id = :id", Db.p("id", licenceId), String.class));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("licence", lic);
        r.put("station", Map.of("id", stationId, "code", l.get("code"), "name", l.get("name"), "shortName", l.get("shortName")));
        r.put("serverTime", Instant.now());
        r.put("cursor", db.sum("SELECT COALESCE(max(seq), 0) FROM sync_change", Map.of()));
        r.put("idBase", StationLicences.idBase(licenceId));
        return r;
    }

    /** Installation : lignes du périmètre de la station, par pages (clé id croissante ; tables à clé composée en une fois). */
    @GetMapping(value = "/snapshot", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> snapshot(@RequestHeader(value = "X-Station-Code", required = false) String code,
                                           @RequestHeader(value = "X-Licence-Key", required = false) String key,
                                           @RequestParam String table, @RequestParam(defaultValue = "0") long after,
                                           @RequestParam(defaultValue = "2000") int limit) {
        Map<String, Object> l = licence(code, key, true);
        // dès le début de l'installation, le central ne produit plus de données d'exploitation pour cette station
        // (sinon une ligne créée pendant la copie ne serait jamais connue de la station)
        db.update("UPDATE station_licence SET activated_at = COALESCE(activated_at, now()) WHERE id = :id", Db.p("id", id(l, "id")));
        SyncTables.Spec spec = SyncTables.require(table);
        SyncTables.Meta m = tables.meta(table);
        boolean paged = SyncTables.numericId(m);
        int size = Math.max(1, Math.min(limit, 5000));
        String sql = " SELECT to_jsonb(t)::text AS r" + (paged ? ", t.id" : "") + " FROM " + SyncTables.q(table) + " t WHERE ("
                + spec.scope() + ")" + (paged ? " AND t.id > :after ORDER BY t.id LIMIT :l" : "");
        if (!paged && after > 0) {
            return ResponseEntity.ok("{\"rows\":[],\"last\":0,\"more\":false}");
        }
        List<Map<String, Object>> rows = db.list(sql, Db.p("s", id(l, "stationId"), "after", after, "l", size));
        StringBuilder sb = new StringBuilder("{\"rows\":[");
        long last = after;
        for (int i = 0; i < rows.size(); i++) {
            sb.append(i == 0 ? "" : ",").append(rows.get(i).get("r"));
            if (paged) {
                last = ((Number) rows.get(i).get("id")).longValue();
            }
        }
        sb.append("],\"last\":").append(paged ? last : 1).append(",\"more\":").append(paged && rows.size() == size).append('}');
        return ResponseEntity.ok(sb.toString());
    }

    /** Descente : changements du central depuis le curseur, limités au périmètre de la station (dernier état de chaque ligne). */
    @GetMapping(value = "/changes", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> changes(@RequestHeader(value = "X-Station-Code", required = false) String code,
                                          @RequestHeader(value = "X-Licence-Key", required = false) String key,
                                          @RequestParam long since, @RequestParam(defaultValue = "500") int limit) {
        Map<String, Object> l = licence(code, key, true);
        long stationId = id(l, "stationId");
        int size = Math.max(1, Math.min(limit, 2000));
        List<String> down = SyncTables.SPECS.stream().filter(SyncTables.Spec::down).map(SyncTables.Spec::name).toList();
        List<Map<String, Object>> entries = db.list("""
                \sSELECT seq, tbl, pk::text AS pk, op, to_jsonb(changed_at) #>> '{}' AS changed_at FROM sync_change
                WHERE seq > :since AND tbl = ANY(:t) ORDER BY seq LIMIT :l""",
                Db.p("since", since, "t", db.array("text", down.toArray()), "l", size));
        // dernier changement de chaque ligne seulement, à sa place la plus récente
        Map<String, Map<String, Object>> latest = new LinkedHashMap<>();
        for (Map<String, Object> e : entries) {
            String k = e.get("tbl") + "|" + e.get("pk");
            latest.remove(k);
            latest.put(k, e);
        }
        StringBuilder sb = new StringBuilder("{\"changes\":[");
        boolean first = true;
        for (Map<String, Object> e : latest.values()) {
            String tbl = (String) e.get("tbl");
            SyncTables.Spec spec = SyncTables.require(tbl);
            String row = db.value(" SELECT to_jsonb(t)::text FROM " + SyncTables.q(tbl) + " t WHERE" + tables.pkMatch(tbl, "t")
                    + " AND (" + spec.scope() + ")", Db.p("k", e.get("pk"), "s", stationId), String.class);
            boolean exists = row != null || db.count(" SELECT count(*) FROM " + SyncTables.q(tbl) + " t WHERE" + tables.pkMatch(tbl, "t"),
                    Db.p("k", e.get("pk"))) > 0;
            if (row == null && exists) {
                continue; // ligne d'une autre station
            }
            sb.append(first ? "" : ",").append("{\"seq\":").append(e.get("seq")).append(",\"tbl\":\"").append(tbl)
                    .append("\",\"op\":\"").append(row == null ? "DELETE" : e.get("op")).append("\",\"pk\":").append(e.get("pk"))
                    .append(",\"changedAt\":\"").append(e.get("changedAt")).append("\",\"row\":").append(row == null ? "null" : row).append('}');
            first = false;
        }
        long next = entries.isEmpty() ? since : ((Number) entries.get(entries.size() - 1).get("seq")).longValue();
        sb.append("],\"next\":").append(next).append(",\"more\":").append(entries.size() == size).append('}');
        db.update("UPDATE station_licence SET last_pull_at = now(), last_seen_at = now() WHERE id = :id", Db.p("id", id(l, "id")));
        return ResponseEntity.ok(sb.toString());
    }

    public record Push(List<SyncApplier.Change> changes, Integer pending) {}

    /** Montée : changements de la station, appliqués dans l'ordre ; les refus sont renvoyés (et gardés au central). */
    @PostMapping("/push")
    public Map<String, Object> push(@RequestHeader(value = "X-Station-Code", required = false) String code,
                                    @RequestHeader(value = "X-Licence-Key", required = false) String key,
                                    @RequestBody Push p) {
        Map<String, Object> l = licence(code, key, true);
        long licenceId = id(l, "id");
        long stationId = id(l, "stationId");
        List<SyncApplier.Change> changes = p.changes() == null ? List.of() : p.changes();
        SyncApplier.Result res = applier.apply(changes, SyncApplier.Side.UP, stationId);
        for (SyncApplier.Failure f : res.failures()) {
            db.update("""
                    \sINSERT INTO sync_error (licence_id, direction, tbl, pk, message) VALUES (:l, 'MONTANT', :t, CAST(:k AS jsonb), :m)""",
                    Db.p("l", licenceId, "t", f.tbl(), "k", f.pk(), "m", f.message()));
        }
        afterPush(res.applied(), stationId);
        db.update("""
                \sUPDATE station_licence SET last_push_at = now(), last_seen_at = now(), received = received + :n, pending_up = :p WHERE id = :id""",
                Db.p("id", licenceId, "n", res.applied().size(), "p", p.pending()));
        db.update("UPDATE station SET last_seen_at = now() WHERE id = :s", Db.p("s", stationId));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("applied", res.applied().size());
        r.put("skipped", res.skipped());
        r.put("errors", res.failures().stream().map(f -> Map.of("seq", f.seq(), "message", f.message())).toList());
        return r;
    }

    /** Ventes payées par carte rattachées à leur débit ; supervision en direct (flux, tableaux de bord). */
    private void afterPush(List<SyncApplier.Change> applied, long stationId) {
        List<Object> saleIds = new ArrayList<>();
        List<Object> logIds = new ArrayList<>();
        for (SyncApplier.Change c : applied) {
            if (c.row() == null) {
                continue;
            }
            String id = applier.valueOf(c.row(), "id");
            if ("sale".equals(c.tbl()) && id != null) {
                saleIds.add(Long.parseLong(id));
            } else if ("operation_log".equals(c.tbl()) && id != null && "INSERT".equals(c.op())) {
                logIds.add(Long.parseLong(id));
            }
        }
        if (!saleIds.isEmpty()) {
            java.sql.Array ids = db.array("bigint", saleIds.toArray());
            db.update("""
                    \sUPDATE sale s SET card_id = cm.card_id FROM card_movement cm
                    WHERE cm.sale_uuid = s.uuid AND s.id = ANY(:ids) AND s.card_id IS NULL""", Db.p("ids", ids));
            db.update("""
                    \sUPDATE card_movement cm SET sale_id = s.id, employee_id = COALESCE(cm.employee_id, s.employee_id) FROM sale s
                    WHERE cm.sale_uuid = s.uuid AND s.id = ANY(:ids) AND cm.sale_id IS NULL""", Db.p("ids", ids));
            live.publish("sale", stationId, Map.of("stationId", stationId, "count", saleIds.size()));
        }
        for (Object id : logIds) {
            Map<String, Object> entry = db.one(JournalController.SELECT + " WHERE o.id = :id", Db.p("id", id));
            if (entry != null) {
                live.publish("operation", stationId, entry);
            }
        }
    }

    // ------------------------------------------------------------------ cartes (en ligne seulement)

    public record ChargeLine(String productCode, BigDecimal quantity, boolean withDeposit) {}

    public record CardCharge(UUID uuid, String cardNumber, String pin, boolean requirePin, String mode, List<ChargeLine> lines,
                             Instant at, Long employeeId) {}

    /**
     * Paiement par carte d'une vente faite dans l'application station : prix selon le profil du titulaire, contrôle
     * complet de la carte puis débit. Idempotent (uuid de la vente) : un renvoi après une coupure ne débite pas deux fois.
     */
    @PostMapping("/card-charge")
    @Transactional
    public Map<String, Object> cardCharge(@RequestHeader(value = "X-Station-Code", required = false) String code,
                                          @RequestHeader(value = "X-Licence-Key", required = false) String key,
                                          @RequestBody CardCharge f) {
        Map<String, Object> l = licence(code, key, true);
        long stationId = id(l, "stationId");
        if (f.uuid() == null || f.lines() == null || f.lines().isEmpty()) {
            throw new ApiException("Vente incomplète");
        }
        Map<String, Object> card = cards.find(f.cardNumber(), null);
        String profile = card.get("holderProfile") == null ? "GRAND_PUBLIC" : (String) card.get("holderProfile");
        if ("CLUB".equals(card.get("typeCode")) && club.perks(card)) {
            profile = "CLUB";
        }
        List<CardService.Item> items = new ArrayList<>();
        List<Map<String, Object>> priced = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        for (ChargeLine line : f.lines()) {
            Map<String, Object> p = db.require("SELECT id, code, name, category, deposit_amount FROM product WHERE code = :c AND active",
                    Db.p("c", line.productCode()), "Produit inconnu : " + line.productCode());
            long unit = sales.price(id(p, "id"), profile);
            if (line.withDeposit() && p.get("depositAmount") != null) {
                unit += ((Number) p.get("depositAmount")).longValue();
            }
            long amount = line.quantity().multiply(BigDecimal.valueOf(unit)).setScale(0, RoundingMode.HALF_UP).longValue();
            items.add(new CardService.Item((String) p.get("code"), (String) p.get("category"), amount, line.quantity()));
            priced.add(Map.of("productCode", p.get("code"), "unitPrice", unit, "amount", amount));
            parts.add(line.quantity().stripTrailingZeros().toPlainString().replace('.', ',')
                    + ("CARBURANT".equals(p.get("category")) ? " L " : " × ") + p.get("name"));
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("profile", profile);
        r.put("lines", priced);
        r.put("total", items.stream().mapToLong(CardService.Item::amount).sum());
        r.put("holderName", card.get("holderName"));
        Long done = db.value("SELECT -amount FROM card_movement WHERE sale_uuid = :u", Db.p("u", f.uuid()), Long.class);
        if (done != null) {
            r.put("duplicate", true);
            r.put("total", done);
            return r;
        }
        Instant at = f.at() == null ? Instant.now() : f.at();
        Map<String, Object> after = cards.charge(new CardService.Charge(null, id(card, "id"), f.pin(), f.requirePin(), stationId,
                f.mode(), items, LocalDateTime.ofInstant(at, zone)), String.join(", ", parts) + " (application station)", null);
        db.update("""
                \sUPDATE card_movement SET sale_uuid = :u, employee_id = (SELECT id FROM employee WHERE id = :e)
                WHERE id = (SELECT max(id) FROM card_movement WHERE card_id = :c AND kind = 'VENTE' AND sale_id IS NULL AND sale_uuid IS NULL)""",
                Db.p("u", f.uuid(), "e", f.employeeId(), "c", card.get("id")));
        r.put("balance", after.get("balance"));
        return r;
    }

    public record CardAuthorize(String cardNumber, String pin, String productCode, String mode) {}

    /** Pré-autorisation d'une pompe (mode autonome) : montant et volume maximum pour cette carte. */
    @PostMapping("/card-authorize")
    public Map<String, Object> cardAuthorize(@RequestHeader(value = "X-Station-Code", required = false) String code,
                                             @RequestHeader(value = "X-Licence-Key", required = false) String key,
                                             @RequestBody CardAuthorize f) {
        Map<String, Object> l = licence(code, key, true);
        long stationId = id(l, "stationId");
        Map<String, Object> p = db.require("SELECT id, category FROM product WHERE code = :c", Db.p("c", f.productCode()), "Produit inconnu");
        boolean autonomous = "AUTONOME".equals(f.mode());
        Map<String, Object> res = cards.authorize(new CardService.Charge(f.cardNumber(), null, f.pin(), autonomous, stationId, f.mode(),
                List.of(new CardService.Item(f.productCode(), (String) p.get("category"), 0)), LocalDateTime.now(zone)));
        String profile = db.value("SELECT h.profile FROM card c JOIN holder h ON h.id = c.holder_id WHERE c.id = :c",
                Db.p("c", res.get("cardId")), String.class);
        long unit = sales.price(id(p, "id"), profile == null ? "GRAND_PUBLIC" : profile);
        long max = ((Number) res.get("maxAmount")).longValue();
        res.put("productCode", f.productCode());
        res.put("unitPrice", unit);
        res.put("maxLiters", unit == 0 ? BigDecimal.ZERO : BigDecimal.valueOf(max).divide(BigDecimal.valueOf(unit), 2, RoundingMode.DOWN));
        res.put("mode", f.mode());
        res.put("authorized", max > 0);
        res.remove("number");
        return res;
    }
}
