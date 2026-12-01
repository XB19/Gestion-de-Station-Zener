package tg.zener.station.node;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tg.zener.station.common.Db;

/**
 * État de l'application station : licence (statut, validité, modules, gardés en base pour fonctionner
 * hors connexion), installation, connexion au central, dernière synchronisation. Lu par l'API (/api/node),
 * les droits des comptes (modules) et le garde-fou des écritures.
 */
@Component
public class NodeState {

    private final Db db;
    private final NodeConfig node;

    private volatile boolean online;
    private volatile Instant lastContactAt;
    private volatile String lastError;
    private volatile boolean bootstrapping;
    private volatile List<String> modules;
    private volatile String status;
    private volatile LocalDate validUntil;
    private volatile Boolean bootstrapped;

    public NodeState(Db db, NodeConfig node) {
        this.db = db;
        this.node = node;
    }

    public String get(String key) {
        try {
            return db.value("SELECT value FROM setting WHERE key = :k", Db.p("k", key), String.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public void put(String key, String value) {
        db.update("""
                \sINSERT INTO setting (key, value, updated_at) VALUES (:k, :v, now())
                ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = now()""", Db.p("k", key, "v", value == null ? "" : value));
    }

    /** Licence reçue du central (à chaque contact) : gardée pour les périodes sans connexion. */
    public void licence(String status, LocalDate validUntil, List<String> modules) {
        this.status = status;
        this.validUntil = validUntil;
        this.modules = List.copyOf(modules);
        put("node.licence_status", status);
        put("node.licence_valid_until", validUntil == null ? "" : validUntil.toString());
        put("node.modules", String.join(",", modules));
    }

    public List<String> modules() {
        if (modules == null) {
            String m = get("node.modules");
            modules = m == null || m.isBlank() ? List.of() : Arrays.stream(m.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
        return modules;
    }

    public String status() {
        if (status == null) {
            String s = get("node.licence_status");
            status = s == null || s.isBlank() ? "INCONNU" : s;
        }
        return status;
    }

    public LocalDate validUntil() {
        if (validUntil == null) {
            String v = get("node.licence_valid_until");
            validUntil = v == null || v.isBlank() ? null : LocalDate.parse(v);
        }
        return validUntil;
    }

    public boolean bootstrapped() {
        if (bootstrapped == null || !bootstrapped) {
            bootstrapped = "true".equals(get("node.bootstrapped"));
        }
        return bootstrapped;
    }

    public void markBootstrapped() {
        put("node.bootstrapped", "true");
        bootstrapped = true;
    }

    /** L'application peut-elle enregistrer des opérations ? (installée, licence active et valide) */
    public boolean usable() {
        return node.isCentral() || (bootstrapped() && "ACTIVE".equals(status()) && validUntil() != null && !validUntil().isBefore(LocalDate.now()));
    }

    /** Raison pour laquelle l'application est en consultation seule. */
    public String blockedReason() {
        if (!bootstrapped()) {
            return "Application de la station en cours d'installation : connexion au serveur central nécessaire";
        }
        return switch (status()) {
            case "SUSPENDUE" -> "Licence de la station suspendue : consultation seulement";
            case "REVOQUEE" -> "Licence de la station révoquée : consultation seulement";
            case "ACTIVE" -> "Licence de la station expirée le " + validUntil() + " : consultation seulement";
            default -> "Licence de la station non vérifiée";
        };
    }

    public long stationId() {
        String s = get("node.station_id");
        return s == null || s.isBlank() ? 0 : Long.parseLong(s);
    }

    public long pending() {
        return db.count("SELECT count(*) FROM sync_change WHERE attempts < 5", Map.of());
    }

    public long failed() {
        return db.count("SELECT count(*) FROM sync_change WHERE attempts >= 5", Map.of());
    }

    public boolean online() {
        return online;
    }

    public void contact(boolean ok, String error) {
        online = ok;
        lastError = error;
        if (ok) {
            lastContactAt = Instant.now();
        }
    }

    public Instant lastContactAt() {
        return lastContactAt;
    }

    public String lastError() {
        return lastError;
    }

    public boolean bootstrapping() {
        return bootstrapping;
    }

    public void bootstrapping(boolean b) {
        bootstrapping = b;
    }
}
