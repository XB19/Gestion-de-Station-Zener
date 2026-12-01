package tg.zener.station.sync;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tg.zener.station.common.Db;
import tg.zener.station.node.NodeConfig;

/**
 * Au central : une station qui a son application gère elle-même son exploitation (mode, plages, pistolets, cuves,
 * postes types, piges et réceptions). Ces modifications sont refusées au central, sinon la station les écraserait.
 */
@Component
public class LocalStationGuard extends OncePerRequestFilter {

    private static final Pattern STATION = Pattern.compile("^/api/stations/(\\d+)/(mode|auto-switch|windows|pumps|tanks|shift-configs)(/.*)?$");
    private static final Pattern TANK = Pattern.compile("^/api/tanks/(\\d+)/(readings|deliveries)$");

    private final NodeConfig node;
    private final Db db;

    public LocalStationGuard(NodeConfig node, Db db) {
        this.node = node;
        this.db = db;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        String m = req.getMethod();
        return node.isStation() || "GET".equals(m) || "HEAD".equals(m) || "OPTIONS".equals(m) || !req.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String uri = req.getRequestURI();
        Long station = null;
        Matcher m = STATION.matcher(uri);
        if (m.matches()) {
            station = Long.parseLong(m.group(1));
        } else {
            Matcher t = TANK.matcher(uri);
            if (t.matches()) {
                station = db.value("SELECT station_id FROM tank WHERE id = :t", Db.p("t", Long.parseLong(t.group(1))), Long.class);
            }
        }
        if (station != null && db.count("SELECT count(*) FROM station s WHERE s.id = :s AND" + StationLicences.localStation("s.id"),
                Db.p("s", station)) > 0) {
            res.setStatus(409);
            res.setContentType("application/json;charset=UTF-8");
            res.getOutputStream().write(("{\"code\":\"STATION_LOCALE\",\"message\":\"Cette station a son application : ce réglage se fait "
                    + "sur place, dans l'application de la station\"}").getBytes(StandardCharsets.UTF_8));
            return;
        }
        chain.doFilter(req, res);
    }

    /** État de l'application d'une station (pour la fiche station du central). */
    public static Map<String, Object> describe(Db db, long stationId) {
        return db.one("""
                \sSELECT l.id, l.status, l.valid_until, l.modules, l.activated_at, l.last_seen_at, l.last_push_at, l.pending_up, l.app_version,
                       l.last_seen_at > now() - interval '2 minutes' AS online
                FROM station_licence l WHERE l.station_id = :s AND l.status <> 'REVOQUEE'""", Db.p("s", stationId));
    }
}
