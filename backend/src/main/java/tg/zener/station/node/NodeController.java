package tg.zener.station.node;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Mode du serveur et, pour une application station, état de la licence et de la synchronisation (lu sans connexion). */
@RestController
public class NodeController {

    private final NodeConfig node;
    private final NodeState state;

    public NodeController(NodeConfig node, NodeState state) {
        this.node = node;
        this.state = state;
    }

    @GetMapping("/api/node")
    public Map<String, Object> info() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("mode", node.isStation() ? "station" : "central");
        r.put("version", node.version());
        if (node.isCentral()) {
            return r;
        }
        r.put("stationCode", node.stationCode());
        r.put("stationName", state.get("node.station_name"));
        r.put("bootstrapped", state.bootstrapped());
        r.put("bootstrapping", state.bootstrapping());
        r.put("usable", state.usable());
        r.put("blockedReason", state.usable() ? null : state.blockedReason());
        r.put("online", state.online());
        r.put("lastContactAt", state.lastContactAt());
        r.put("lastSyncAt", state.get("node.last_sync_at"));
        r.put("lastError", state.lastError());
        r.put("pending", state.bootstrapped() ? state.pending() : 0);
        r.put("failed", state.bootstrapped() ? state.failed() : 0);
        Map<String, Object> lic = new LinkedHashMap<>();
        lic.put("status", state.status());
        lic.put("validUntil", state.validUntil());
        lic.put("modules", Modules.describe(state.modules()));
        r.put("licence", lic);
        return r;
    }
}
