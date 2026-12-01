package tg.zener.station.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tg.zener.station.common.Db;

/**
 * Application des changements reçus de l'autre côté : insertion ou mise à jour d'une ligne avec le même
 * identifiant (jsonb_populate_record), ou suppression. Chaque changement est isolé par un point de reprise :
 * une ligne refusée (contrainte, référence manquante) n'empêche pas les autres. Les lignes appliquées
 * ne sont pas relevées à nouveau par sync_capture (paramètre de session app.sync_apply).
 */
@Service
public class SyncApplier {

    /** Changement transporté : table, opération (INSERT, UPDATE, DELETE), clé et ligne en JSON, date du changement. */
    public record Change(long seq, String tbl, String op, String pk, String row, String changedAt) {}

    public record Failure(long seq, String tbl, String pk, String message) {}

    public record Result(List<Change> applied, List<Failure> failures, int skipped) {}

    /** Sens : DOWN = ligne reçue du central (côté station), UP = ligne reçue d'une station (côté central). */
    public enum Side { DOWN, UP, BOOTSTRAP }

    private final Db db;
    private final SyncTables tables;
    private final TransactionTemplate tx;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> sqlCache = new ConcurrentHashMap<>();

    public SyncApplier(Db db, SyncTables tables, PlatformTransactionManager tm) {
        this.db = db;
        this.tables = tables;
        this.tx = new TransactionTemplate(tm);
    }

    /**
     * Applique les changements dans une transaction, chacun derrière un point de reprise.
     * stationId : station de la licence (côté central, contrôle du périmètre) ; null côté station.
     */
    public Result apply(List<Change> changes, Side side, Long stationId) {
        List<Change> applied = new ArrayList<>();
        List<Failure> failures = new ArrayList<>();
        int[] skipped = {0};
        tx.executeWithoutResult(status -> {
            db.value("SELECT set_config('app.sync_apply', 'on', true)", Map.of(), String.class);
            for (Change c : changes) {
                Object sp = status.createSavepoint();
                try {
                    if (applyOne(c, side, stationId)) {
                        applied.add(c);
                    } else {
                        skipped[0]++;
                    }
                    status.releaseSavepoint(sp);
                } catch (RuntimeException e) {
                    status.rollbackToSavepoint(sp);
                    failures.add(new Failure(c.seq(), c.tbl(), c.pk(), message(e)));
                }
            }
        });
        return new Result(applied, failures, skipped[0]);
    }

    private boolean applyOne(Change c, Side side, Long stationId) {
        SyncTables.Spec spec = SyncTables.require(c.tbl());
        if (side == Side.UP && !spec.up() || side == Side.DOWN && !spec.down()) {
            throw new IllegalArgumentException("Sens de synchronisation non autorisé pour " + c.tbl());
        }
        boolean delete = "DELETE".equals(c.op()) || c.row() == null;
        // modifiable des deux côtés : la dernière modification l'emporte
        if (spec.owner() == SyncTables.Owner.BOTH && !"station".equals(spec.name())) {
            if (side == Side.DOWN && db.count("SELECT count(*) FROM sync_change WHERE tbl = :t AND pk = CAST(:k AS jsonb)",
                    Db.p("t", c.tbl(), "k", c.pk())) > 0) {
                return false; // modification locale pas encore envoyée : elle partira et sera comparée au central
            }
            if (side == Side.UP && c.changedAt() != null) {
                if (db.count("""
                        \sSELECT count(*) FROM sync_change
                        WHERE tbl = :t AND pk = CAST(:k AS jsonb) AND changed_at > CAST(:at AS timestamptz)""",
                        Db.p("t", c.tbl(), "k", c.pk(), "at", c.changedAt())) > 0) {
                    return false; // modifiée plus récemment au central : la version du central redescendra
                }
            }
        }
        if (side == Side.UP) {
            checkScope(spec, c, stationId, delete);
        }
        if (delete) {
            if (spec.insertOnly()) {
                return false;
            }
            return db.update("DELETE FROM " + SyncTables.q(c.tbl()) + " t WHERE" + tables.pkMatch(c.tbl(), "t"), Db.p("k", c.pk())) > 0;
        }
        String row = side == Side.UP ? c.row() : strip(c.row(), spec.nullOnStation());
        db.update(upsertSql(spec, side), Db.p("r", row));
        return true;
    }

    /** Une station n'écrit que dans son périmètre. */
    private void checkScope(SyncTables.Spec spec, Change c, Long stationId, boolean delete) {
        String scope = spec.upScopeOrScope();
        boolean ok = delete
                ? db.count("SELECT count(*) FROM " + SyncTables.q(c.tbl()) + " t WHERE" + tables.pkMatch(c.tbl(), "t")
                        + " AND NOT (" + scope + ")", Db.p("k", c.pk(), "s", stationId)) == 0
                : db.count("SELECT count(*) FROM jsonb_populate_record(NULL::" + SyncTables.q(c.tbl()) + ", CAST(:r AS jsonb)) t WHERE "
                        + scope, Db.p("r", c.row(), "s", stationId)) > 0;
        if (!ok) {
            throw new IllegalArgumentException("Ligne hors du périmètre de la station");
        }
    }

    private String upsertSql(SyncTables.Spec spec, Side side) {
        return sqlCache.computeIfAbsent(spec.name() + ":" + side, k -> {
            SyncTables.Meta m = tables.meta(spec.name());
            List<String> insert = m.columns().stream().filter(c -> !spec.never().contains(c)).toList();
            Set<String> updatable = new HashSet<>(insert);
            m.pk().forEach(updatable::remove);
            if (side == Side.DOWN && spec.downCols() != null) {
                updatable.retainAll(spec.downCols());
            }
            if (side == Side.UP) {
                if (spec.upCols() != null) {
                    updatable.retainAll(spec.upCols());
                }
                updatable.removeAll(spec.centralKeeps());
            }
            List<String> update = insert.stream().filter(updatable::contains).toList();
            String conflict = spec.insertOnly() || update.isEmpty() ? " DO NOTHING"
                    : " DO UPDATE SET " + String.join(", ", update.stream().map(c -> SyncTables.q(c) + " = EXCLUDED." + SyncTables.q(c)).toList());
            return " INSERT INTO " + SyncTables.q(spec.name()) + " (" + SyncTables.cols(insert, null) + ") SELECT "
                    + SyncTables.cols(insert, "x") + " FROM jsonb_populate_record(NULL::" + SyncTables.q(spec.name())
                    + ", CAST(:r AS jsonb)) x ON CONFLICT (" + SyncTables.cols(m.pk(), null) + ")" + conflict;
        });
    }

    /** Ligne JSON sans certaines colonnes (elles prennent alors la valeur NULL). */
    public String strip(String row, Set<String> cols) {
        if (row == null || cols.isEmpty()) {
            return row;
        }
        try {
            ObjectNode n = (ObjectNode) json.readTree(row);
            cols.forEach(n::remove);
            return json.writeValueAsString(n);
        } catch (Exception e) {
            throw new IllegalArgumentException("Ligne JSON illisible", e);
        }
    }

    /** Valeur d'une colonne dans une ligne JSON (texte brut JSON, null si absente). */
    public String valueOf(String row, String col) {
        try {
            JsonNode v = json.readTree(row).get(col);
            return v == null || v.isNull() ? null : v.isTextual() ? v.asText() : v.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public Map<String, Object> pkOf(String row, List<String> pk) {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            JsonNode n = json.readTree(row);
            for (String c : pk) {
                JsonNode v = n.get(c);
                m.put(c, v == null || v.isNull() ? null : v.isNumber() ? v.numberValue() : v.asText());
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("Ligne JSON illisible", e);
        }
        return m;
    }

    static String message(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        return m.length() > 500 ? m.substring(0, 500) : m;
    }
}
