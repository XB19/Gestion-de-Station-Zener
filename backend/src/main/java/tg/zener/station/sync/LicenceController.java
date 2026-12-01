package tg.zener.station.sync;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tg.zener.station.common.ApiException;
import tg.zener.station.common.Db;
import tg.zener.station.journal.Journal;
import tg.zener.station.node.Modules;
import tg.zener.station.node.NodeConfig;
import tg.zener.station.security.Auth;

/**
 * Applications station vues du central : licences (clé, modules, validité), état de chaque application
 * (en ligne, dernière synchronisation, opérations en attente, erreurs). Droit CLIENTS_LICENCES (Admin).
 */
@RestController
@RequestMapping("/api/station-licences")
@PreAuthorize("hasAuthority('CLIENTS_LICENCES')")
public class LicenceController {

    private static final String SELECT = """
            \sSELECT l.id, l.station_id, s.code AS station_code, s.name AS station_name, s.short_name, s.type AS station_type,
                   c.name AS client_name, m.first_name || ' ' || m.last_name AS manager_name, m.email AS manager_email,
                   l.key_prefix, l.modules, l.status, l.status_reason, l.valid_until, l.note, l.issued_at,
                   i.first_name || ' ' || i.last_name AS issued_by_name, l.activated_at, l.last_seen_at, l.last_push_at, l.last_pull_at,
                   l.app_version, l.node_ip, l.pending_up, l.received,
                   l.valid_until < current_date AS expired, l.valid_until - current_date AS days_left,
                   CASE WHEN l.last_seen_at > now() - interval '2 minutes' THEN 'EN_LIGNE'
                        WHEN l.last_seen_at IS NULL THEN 'JAMAIS' ELSE 'HORS_LIGNE' END AS node_status,
                   (SELECT count(*) FROM sync_error e WHERE e.licence_id = l.id AND e.at > now() - interval '24 hours') AS errors_24h
            FROM station_licence l JOIN station s ON s.id = l.station_id
            LEFT JOIN client c ON c.id = s.client_id LEFT JOIN employee m ON m.id = s.manager_id
            LEFT JOIN employee i ON i.id = l.issued_by""";

    private final Db db;
    private final Journal journal;
    private final NodeConfig node;

    public LicenceController(Db db, Journal journal, NodeConfig node) {
        this.db = db;
        this.journal = journal;
        this.node = node;
    }

    private void centralOnly() {
        if (node.isStation()) {
            throw ApiException.forbidden("Les licences se gèrent depuis l'application centrale");
        }
    }

    @GetMapping
    public Map<String, Object> list() {
        centralOnly();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("items", db.list(SELECT + " ORDER BY l.status = 'REVOQUEE', s.code"));
        r.put("modules", Modules.describe(null));
        r.put("availableStations", db.list("""
                \sSELECT s.id, s.code, s.name, s.type FROM station s
                WHERE s.active AND NOT EXISTS (SELECT 1 FROM station_licence l WHERE l.station_id = s.id AND l.status <> 'REVOQUEE')
                ORDER BY s.code"""));
        return r;
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable long id) {
        centralOnly();
        Map<String, Object> l = db.require(SELECT + " WHERE l.id = :id", Db.p("id", id), "Licence introuvable");
        l.put("errors", db.list("""
                \sSELECT id, direction, tbl, pk, message, at FROM sync_error WHERE licence_id = :id ORDER BY at DESC LIMIT 50""",
                Db.p("id", id)));
        return l;
    }

    public record LicenceForm(@NotNull Long stationId, List<String> modules, LocalDate validUntil, String note) {}

    /** Nouvelle licence : la clé n'est renvoyée qu'ici (et à chaque nouvelle clé). */
    @PostMapping
    @Transactional
    public Map<String, Object> create(@Valid @RequestBody LicenceForm f) {
        centralOnly();
        Map<String, Object> s = db.require("SELECT id, code, name FROM station WHERE id = :id AND active", Db.p("id", f.stationId()),
                "Station introuvable");
        if (db.count("SELECT count(*) FROM station_licence WHERE station_id = :s AND status <> 'REVOQUEE'", Db.p("s", f.stationId())) > 0) {
            throw ApiException.conflict("Cette station a déjà une licence (révoquez-la pour en émettre une autre)");
        }
        LocalDate until = f.validUntil() == null ? StationLicences.defaultValidity() : f.validUntil();
        if (until.isBefore(LocalDate.now())) {
            throw new ApiException("La date de fin de validité est déjà passée");
        }
        List<String> modules = Modules.clean(f.modules());
        String key = StationLicences.newKey();
        long id = db.insert("""
                \sINSERT INTO station_licence (station_id, key_hash, key_prefix, modules, valid_until, note, issued_by)
                VALUES (:s, :h, :p, :m, :u, :n, :by)""",
                Db.p("s", f.stationId(), "h", StationLicences.hash(key), "p", StationLicences.prefix(key),
                        "m", db.array("text", modules.toArray()), "u", until, "n", blank(f.note()), "by", Auth.user().id()));
        journal.audit("LICENCE_STATION", Journal.MODIFICATIONS, "Licence d'application station émise",
                s.get("name") + " · modules : " + (modules.isEmpty() ? "exploitation seule" : String.join(", ", modules)) + " · jusqu'au " + until,
                null, Map.of("modules", modules, "validUntil", until.toString()), null, f.stationId());
        return withKey(id, key, (String) s.get("code"));
    }

    public record UpdateForm(List<String> modules, LocalDate validUntil, String note) {}

    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id, @RequestBody UpdateForm f) {
        centralOnly();
        Map<String, Object> before = db.require("SELECT station_id, modules, valid_until, status FROM station_licence WHERE id = :id",
                Db.p("id", id), "Licence introuvable");
        if ("REVOQUEE".equals(before.get("status"))) {
            throw ApiException.conflict("Licence révoquée");
        }
        List<String> modules = f.modules() == null ? StationLicences.modules(before) : Modules.clean(f.modules());
        LocalDate until = f.validUntil() == null ? (LocalDate) before.get("validUntil") : f.validUntil();
        db.update("UPDATE station_licence SET modules = :m, valid_until = :u, note = COALESCE(:n, note) WHERE id = :id",
                Db.p("id", id, "m", db.array("text", modules.toArray()), "u", until, "n", blank(f.note())));
        journal.audit("LICENCE_STATION", Journal.MODIFICATIONS, "Licence d'application station modifiée",
                "Modules : " + (modules.isEmpty() ? "exploitation seule" : String.join(", ", modules)) + " · jusqu'au " + until,
                Map.of("modules", StationLicences.modules(before), "validUntil", String.valueOf(before.get("validUntil"))),
                Map.of("modules", modules, "validUntil", until.toString()), null, ((Number) before.get("stationId")).longValue());
        return get(id);
    }

    public record ReasonForm(@NotBlank String reason) {}

    @PostMapping("/{id}/suspend")
    public Map<String, Object> suspend(@PathVariable long id, @Valid @RequestBody ReasonForm f) {
        return setStatus(id, "SUSPENDUE", f.reason(), "Licence d'application station suspendue");
    }

    @PostMapping("/{id}/reactivate")
    public Map<String, Object> reactivate(@PathVariable long id) {
        return setStatus(id, "ACTIVE", null, "Licence d'application station réactivée");
    }

    /** Révocation définitive : l'application de la station ne peut plus se synchroniser ; le central reprend la station. */
    @PostMapping("/{id}/revoke")
    public Map<String, Object> revoke(@PathVariable long id, @Valid @RequestBody ReasonForm f) {
        return setStatus(id, "REVOQUEE", f.reason(), "Licence d'application station révoquée");
    }

    private Map<String, Object> setStatus(long id, String status, String reason, String title) {
        centralOnly();
        Map<String, Object> l = db.require("SELECT station_id, status FROM station_licence WHERE id = :id", Db.p("id", id), "Licence introuvable");
        if ("REVOQUEE".equals(l.get("status"))) {
            throw ApiException.conflict("Licence révoquée");
        }
        db.update("UPDATE station_licence SET status = :st, status_reason = :r WHERE id = :id",
                Db.p("id", id, "st", status, "r", blank(reason)));
        journal.audit("LICENCE_STATION", Journal.MODIFICATIONS, title, reason == null ? "" : reason,
                Map.of("status", l.get("status")), Map.of("status", status), reason, ((Number) l.get("stationId")).longValue());
        return get(id);
    }

    /** Nouvelle clé (clé perdue ou divulguée) : l'ancienne ne fonctionne plus. */
    @PostMapping("/{id}/regenerate-key")
    public Map<String, Object> regenerate(@PathVariable long id) {
        centralOnly();
        Map<String, Object> l = db.require("""
                \sSELECT l.station_id, l.status, s.code FROM station_licence l JOIN station s ON s.id = l.station_id WHERE l.id = :id""",
                Db.p("id", id), "Licence introuvable");
        if ("REVOQUEE".equals(l.get("status"))) {
            throw ApiException.conflict("Licence révoquée");
        }
        String key = StationLicences.newKey();
        db.update("UPDATE station_licence SET key_hash = :h, key_prefix = :p WHERE id = :id",
                Db.p("id", id, "h", StationLicences.hash(key), "p", StationLicences.prefix(key)));
        journal.audit("LICENCE_STATION", Journal.MODIFICATIONS, "Nouvelle clé de licence d'application station", "Ancienne clé désactivée",
                null, null, null, ((Number) l.get("stationId")).longValue());
        return withKey(id, key, (String) l.get("code"));
    }

    private Map<String, Object> withKey(long id, String key, String stationCode) {
        Map<String, Object> r = get(id);
        r.put("key", key);
        r.put("install", Map.of("APP_MODE", "station", "STATION_CODE", stationCode, "LICENCE_KEY", key,
                "CENTRAL_URL", "https://<adresse du serveur central>", "DEMO_DATA", "false"));
        return r;
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
