package tg.zener.station.sync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import tg.zener.station.common.ApiException;
import tg.zener.station.common.Db;

/**
 * Licences des applications station (au central). Une clé par station, affichée une seule fois et gardée
 * sous forme d'empreinte. La licence dit si l'application peut travailler (active, dans sa validité) et
 * quels modules elle ouvre.
 */
@Service
public class StationLicences {

    /** Station gérée par son application (installée) : le central ne produit plus lui-même ses données. */
    public static String localStation(String stationIdExpr) {
        return " EXISTS (SELECT 1 FROM station_licence sl WHERE sl.station_id = " + stationIdExpr
                + " AND sl.activated_at IS NOT NULL AND sl.status <> 'REVOQUEE')";
    }

    /** Plage d'identifiants réservée aux lignes créées par la station de cette licence. */
    public static long idBase(long licenceId) {
        return licenceId * 1_000_000_000_000L;
    }

    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Db db;

    public StationLicences(Db db) {
        this.db = db;
    }

    /** Nouvelle clé : ZSL-XXXXX-XXXXX-XXXXX-XXXXX (environ 100 bits). */
    public static String newKey() {
        StringBuilder sb = new StringBuilder("ZSL");
        for (int g = 0; g < 4; g++) {
            sb.append('-');
            for (int i = 0; i < 5; i++) {
                sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
        }
        return sb.toString();
    }

    public static String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.trim().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String prefix(String key) {
        return key.substring(0, Math.min(9, key.length()));
    }

    /**
     * Licence d'une station d'après son code et sa clé. requireUsable : refuse une licence suspendue, révoquée
     * ou expirée (l'échange « hello » la lit quand même pour en donner l'état à la station).
     */
    public Map<String, Object> authenticate(String stationCode, String key, boolean requireUsable) {
        if (stationCode == null || key == null || stationCode.isBlank() || key.isBlank()) {
            throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "LICENCE", "Code de station et clé de licence requis");
        }
        Map<String, Object> l = db.one("""
                \sSELECT l.id, l.station_id, l.status, l.valid_until, l.modules, l.activated_at, s.code, s.name, s.short_name,
                       l.valid_until < current_date AS expired
                FROM station_licence l JOIN station s ON s.id = l.station_id
                WHERE s.code = :c AND l.key_hash = :h""", Db.p("c", stationCode.trim(), "h", hash(key)));
        if (l == null) {
            throw new ApiException(org.springframework.http.HttpStatus.UNAUTHORIZED, "LICENCE", "Clé de licence inconnue pour cette station");
        }
        if (requireUsable) {
            requireUsable(l);
        }
        return l;
    }

    public static void requireUsable(Map<String, Object> l) {
        if (!"ACTIVE".equals(l.get("status"))) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "LICENCE",
                    "REVOQUEE".equals(l.get("status")) ? "Licence révoquée" : "Licence suspendue");
        }
        if (Boolean.TRUE.equals(l.get("expired"))) {
            throw new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "LICENCE",
                    "Licence expirée le " + l.get("validUntil"));
        }
    }

    @SuppressWarnings("unchecked")
    public static List<String> modules(Map<String, Object> l) {
        Object m = l.get("modules");
        return m == null ? List.of() : ((List<Object>) m).stream().map(String::valueOf).toList();
    }

    public static LocalDate defaultValidity() {
        return LocalDate.now().plusYears(1);
    }
}
