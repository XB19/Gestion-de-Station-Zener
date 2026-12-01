package tg.zener.station.node;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tg.zener.station.common.ApiException;
import tg.zener.station.common.Db;
import tg.zener.station.sync.SyncApplier;
import tg.zener.station.sync.SyncTables;

/**
 * Travail de fond de l'application station, toutes les 5 secondes :
 * <ol>
 *   <li>contact du central (hello) : état de la licence et modules ;</li>
 *   <li>première fois : installation (copie du périmètre de la station, plage d'identifiants réservée) ;</li>
 *   <li>ensuite : envoi des opérations de la station, puis réception des changements du central.</li>
 * </ol>
 * Sans connexion, la station continue de travailler : ses opérations s'accumulent et partent au retour du réseau.
 */
@Component
public class StationNode {

    private static final Logger log = LoggerFactory.getLogger(StationNode.class);
    private static final int BATCH = 500;

    private final NodeConfig node;
    private final NodeState state;
    private final CentralClient central;
    private final Db db;
    private final SyncTables tables;
    private final SyncApplier applier;
    private final ReentrantLock lock = new ReentrantLock();

    public StationNode(NodeConfig node, NodeState state, CentralClient central, Db db, SyncTables tables, SyncApplier applier) {
        this.node = node;
        this.state = state;
        this.central = central;
        this.db = db;
        this.tables = tables;
        this.applier = applier;
    }

    @Scheduled(fixedDelay = 5_000, initialDelay = 3_000)
    public void tick() {
        if (node.isCentral() || !lock.tryLock()) {
            return;
        }
        try {
            JsonNode hello = hello();
            if (!state.usable() && state.bootstrapped()) {
                state.contact(true, state.blockedReason());
                return;
            }
            if (!state.bootstrapped()) {
                if (!"ACTIVE".equals(state.status())) {
                    state.contact(true, state.blockedReason());
                    return;
                }
                bootstrap(hello);
            } else {
                push();
                pull();
            }
            state.put("node.last_sync_at", Instant.now().toString());
            state.contact(true, null);
        } catch (ApiException e) {
            state.contact(!CentralClient.OFFLINE.equals(e.code()), e.getMessage());
        } catch (RuntimeException e) {
            log.warn("Synchronisation avec le central : {}", e.getMessage());
            state.contact(false, e.getMessage());
        } finally {
            state.bootstrapping(false);
            lock.unlock();
        }
    }

    private JsonNode hello() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("version", node.version());
        body.put("pending", state.bootstrapped() ? state.pending() : 0);
        body.put("bootstrapped", state.bootstrapped());
        JsonNode h = central.post("/api/sync/hello", body, Duration.ofSeconds(10));
        JsonNode lic = h.path("licence");
        List<String> modules = new ArrayList<>();
        lic.path("modules").forEach(m -> modules.add(m.asText()));
        String until = lic.path("validUntil").asText(null);
        state.licence(lic.path("status").asText("INCONNU"), until == null ? null : LocalDate.parse(until), modules);
        state.put("node.station_id", h.path("station").path("id").asText());
        state.put("node.station_name", h.path("station").path("name").asText());
        state.put("node.licence_id", lic.path("id").asText());
        state.contact(true, null);
        return h;
    }

    // ------------------------------------------------------------------ installation

    /**
     * Copie du périmètre de la station, table par table (parents d'abord). Les références circulaires
     * (gérant de la station, créateur d'un employé) sont posées dans un second passage. Ensuite, les
     * séquences des tables de la station partent de la plage réservée à la licence.
     */
    private void bootstrap(JsonNode hello) {
        state.bootstrapping(true);
        long cursor = hello.path("cursor").asLong();
        long idBase = hello.path("idBase").asLong();
        log.info("Installation de l'application station {} : copie des données depuis le central…", node.stationCode());
        long started = System.currentTimeMillis();
        int total = 0;
        List<SyncApplier.Change> secondPass = new ArrayList<>();
        for (SyncTables.Spec spec : SyncTables.SPECS) {
            long after = 0;
            boolean more = true;
            while (more) {
                JsonNode page = central.get("/api/sync/snapshot?table=" + spec.name() + "&after=" + after + "&limit=2000", Duration.ofSeconds(60));
                List<SyncApplier.Change> changes = new ArrayList<>();
                for (JsonNode r : page.path("rows")) {
                    String row = r.toString();
                    String pk = applier.toJson(applier.pkOf(row, tables.meta(spec.name()).pk()));
                    if (!spec.deferred().isEmpty()) {
                        secondPass.add(new SyncApplier.Change(0, spec.name(), "UPDATE", pk, row, null));
                        row = applier.strip(row, spec.deferred());
                    }
                    changes.add(new SyncApplier.Change(0, spec.name(), "INSERT", pk, row, null));
                }
                SyncApplier.Result res = applier.apply(changes, SyncApplier.Side.BOOTSTRAP, null);
                logFailures(res.failures(), "DESCENDANT");
                total += res.applied().size();
                after = page.path("last").asLong();
                more = page.path("more").asBoolean(false);
            }
        }
        logFailures(applier.apply(secondPass, SyncApplier.Side.BOOTSTRAP, null).failures(), "DESCENDANT");
        reserveIds(idBase);
        state.put("node.cursor", String.valueOf(cursor));
        state.put("node.id_base", String.valueOf(idBase));
        state.markBootstrapped();
        log.info("Application station {} installée : {} lignes en {} s", node.stationCode(), total, (System.currentTimeMillis() - started) / 1000);
    }

    /** Les lignes créées par la station prennent leurs identifiants à partir de la plage de sa licence. */
    private void reserveIds(long base) {
        for (SyncTables.Spec spec : SyncTables.SPECS) {
            if (!spec.up() || !SyncTables.numericId(tables.meta(spec.name()))) {
                continue;
            }
            String seq = db.value("SELECT pg_get_serial_sequence(:t, 'id')", Db.p("t", "public." + spec.name()), String.class);
            if (seq == null) {
                continue;
            }
            long last = db.sum("SELECT last_value FROM " + seq, Map.of());
            if (last < base) {
                db.value("SELECT setval(CAST(:s AS regclass), :b, false)", Db.p("s", seq, "b", base), Long.class);
            }
        }
    }

    // ------------------------------------------------------------------ envoi et réception

    /** Envoi des opérations de la station (dernier état de chaque ligne, dans l'ordre de première modification). */
    private void push() {
        for (int round = 0; round < 10; round++) {
            List<Map<String, Object>> entries = db.list("""
                    \sSELECT seq, tbl, pk::text AS pk, op, to_jsonb(changed_at) #>> '{}' AS changed_at FROM sync_change
                    WHERE attempts < 5 ORDER BY seq LIMIT :l""", Db.p("l", BATCH));
            if (entries.isEmpty()) {
                return;
            }
            Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
            for (Map<String, Object> e : entries) {
                groups.computeIfAbsent(e.get("tbl") + "|" + e.get("pk"), k -> new ArrayList<>()).add(e);
            }
            List<SyncApplier.Change> changes = new ArrayList<>();
            Map<Long, List<Long>> seqsByFirst = new LinkedHashMap<>();
            for (List<Map<String, Object>> g : groups.values()) {
                Map<String, Object> first = g.get(0);
                Map<String, Object> last = g.get(g.size() - 1);
                String tbl = (String) first.get("tbl");
                String pk = (String) first.get("pk");
                String row = SyncTables.spec(tbl).isEmpty() ? null : db.value(" SELECT to_jsonb(t)::text FROM " + SyncTables.q(tbl)
                        + " t WHERE" + tables.pkMatch(tbl, "t"), Db.p("k", pk), String.class);
                boolean inserted = g.stream().anyMatch(x -> "INSERT".equals(x.get("op")));
                long firstSeq = ((Number) first.get("seq")).longValue();
                changes.add(new SyncApplier.Change(firstSeq, tbl, row == null ? "DELETE" : inserted ? "INSERT" : "UPDATE", pk, row,
                        (String) last.get("changedAt")));
                seqsByFirst.put(firstSeq, g.stream().map(x -> ((Number) x.get("seq")).longValue()).toList());
            }
            JsonNode res = central.post("/api/sync/push", Map.of("changes", changes, "pending", state.pending()), Duration.ofSeconds(60));
            Set<Long> failed = new HashSet<>();
            for (JsonNode err : res.path("errors")) {
                long seq = err.path("seq").asLong();
                failed.add(seq);
                List<Long> seqs = seqsByFirst.getOrDefault(seq, List.of(seq));
                db.update("UPDATE sync_change SET attempts = attempts + 1, last_error = :m WHERE seq = ANY(:s)",
                        Db.p("m", err.path("message").asText(), "s", db.array("bigint", seqs.toArray())));
            }
            List<Long> done = new ArrayList<>();
            seqsByFirst.forEach((first, seqs) -> {
                if (!failed.contains(first)) {
                    done.addAll(seqs);
                }
            });
            if (!done.isEmpty()) {
                db.update("DELETE FROM sync_change WHERE seq = ANY(:s)", Db.p("s", db.array("bigint", done.toArray())));
            }
            state.put("node.last_push_at", Instant.now().toString());
            if (entries.size() < BATCH) {
                return;
            }
        }
    }

    /** Réception des changements du central depuis le dernier curseur. */
    private void pull() {
        long cursor = Long.parseLong(java.util.Objects.requireNonNullElse(state.get("node.cursor"), "0"));
        for (int round = 0; round < 10; round++) {
            JsonNode page = central.get("/api/sync/changes?since=" + cursor + "&limit=" + BATCH, Duration.ofSeconds(60));
            List<SyncApplier.Change> changes = new ArrayList<>();
            for (JsonNode c : page.path("changes")) {
                JsonNode row = c.path("row");
                changes.add(new SyncApplier.Change(c.path("seq").asLong(), c.path("tbl").asText(), c.path("op").asText(),
                        c.path("pk").toString(), row.isNull() || row.isMissingNode() ? null : row.toString(), c.path("changedAt").asText(null)));
            }
            if (!changes.isEmpty()) {
                logFailures(applier.apply(changes, SyncApplier.Side.DOWN, null).failures(), "DESCENDANT");
            }
            cursor = page.path("next").asLong(cursor);
            state.put("node.cursor", String.valueOf(cursor));
            if (!page.path("more").asBoolean(false)) {
                return;
            }
        }
    }

    private void logFailures(List<SyncApplier.Failure> failures, String direction) {
        for (SyncApplier.Failure f : failures) {
            db.update("""
                    \sINSERT INTO sync_error (direction, tbl, pk, message) VALUES (:d, :t, CAST(:k AS jsonb), :m)""",
                    Db.p("d", direction, "t", f.tbl(), "k", f.pk(), "m", f.message()));
        }
        if (!failures.isEmpty()) {
            log.warn("Synchronisation : {} ligne(s) refusée(s), ex. {} : {}", failures.size(), failures.get(0).tbl(), failures.get(0).message());
        }
    }
}
