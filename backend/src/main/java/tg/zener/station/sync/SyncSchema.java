package tg.zener.station.sync;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tg.zener.station.common.Db;
import tg.zener.station.node.NodeConfig;

/**
 * Pose les déclencheurs de relevé des changements selon le mode : au central, les tables qui descendent
 * vers les stations ; dans une application station, celles qui montent vers le central.
 */
@Component
@Order(0)
public class SyncSchema implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SyncSchema.class);

    private final Db db;
    private final SyncTables tables;
    private final NodeConfig node;

    public SyncSchema(Db db, SyncTables tables, NodeConfig node) {
        this.db = db;
        this.tables = tables;
        this.node = node;
    }

    @Override
    public void run(ApplicationArguments args) {
        int n = 0;
        for (SyncTables.Spec s : SyncTables.SPECS) {
            boolean capture = node.isStation() ? s.up() : s.down();
            String table = SyncTables.q(s.name());
            if (capture) {
                String keys = String.join(", ", tables.meta(s.name()).pk().stream().map(k -> "'" + k + "'").toList());
                db.update("CREATE OR REPLACE TRIGGER sync_capture AFTER INSERT OR UPDATE OR DELETE ON " + table
                        + " FOR EACH ROW EXECUTE FUNCTION sync_capture(" + keys + ")", Map.of());
                n++;
            } else {
                db.update("DROP TRIGGER IF EXISTS sync_capture ON " + table, Map.of());
            }
        }
        log.info("Synchronisation ({}) : changements relevés sur {} tables", node.isStation() ? "station" : "central", n);
    }

    /** Au central : les changements de plus de 30 jours ne sont plus demandés (une station absente plus longtemps se réinstalle). */
    @Scheduled(cron = "0 40 3 * * *", zone = "${app.timezone}")
    public void prune() {
        if (node.isCentral()) {
            db.update("DELETE FROM sync_change WHERE changed_at < now() - interval '30 days'", Map.of());
            db.update("DELETE FROM sync_error WHERE at < now() - interval '90 days'", Map.of());
        }
    }
}
