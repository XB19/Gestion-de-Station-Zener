package tg.zener.station.node;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tg.zener.station.common.ApiException;
import tg.zener.station.security.Auth;
import tg.zener.station.security.CurrentUser;

/**
 * Application station seulement (après l'authentification) :
 * <ul>
 *   <li>fonctions du central (cartes, titulaires, recharges, validations, Zen Mobility) : la requête est transmise
 *       au central au nom du compte connecté ; hors connexion, elle est refusée ;</li>
 *   <li>licence suspendue, révoquée, expirée ou installation pas terminée : consultation seulement.</li>
 * </ul>
 */
@Component
public class NodeFilter extends OncePerRequestFilter {

    private static final List<String> ONLINE_PREFIXES = List.of("/api/cards", "/api/holders", "/api/card-groups", "/api/recharges",
            "/api/fleets", "/api/validations", "/api/mobility", "/api/tracking", "/api/extractions/cards");
    private static final Pattern EMPLOYEE_CARD = Pattern.compile("^/api/employees/\\d+/card$");

    private final NodeConfig node;
    private final NodeState state;
    private final CentralClient central;
    private final ObjectMapper json;

    public NodeFilter(NodeConfig node, NodeState state, CentralClient central, ObjectMapper json) {
        this.node = node;
        this.state = state;
        this.central = central;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return node.isCentral() || !req.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String uri = req.getRequestURI();
        String method = req.getMethod();
        if ("OPTIONS".equals(method)) {
            chain.doFilter(req, res);
            return;
        }
        if (online(req, uri)) {
            proxy(req, res, uri);
            return;
        }
        boolean write = !"GET".equals(method) && !"HEAD".equals(method);
        if (write && !uri.startsWith("/api/auth/") && !uri.startsWith("/api/hub/heartbeat") && !state.usable()) {
            error(res, 403, "LICENCE", state.blockedReason());
            return;
        }
        chain.doFilter(req, res);
    }

    private static boolean online(HttpServletRequest req, String uri) {
        if (ONLINE_PREFIXES.stream().anyMatch(p -> uri.equals(p) || uri.startsWith(p + "/"))) {
            return true;
        }
        if (EMPLOYEE_CARD.matcher(uri).matches()) {
            return true;
        }
        // prix selon la carte du client
        String card = req.getParameter("cardNumber");
        return uri.equals("/api/sales/quote") && card != null && !card.isBlank();
    }

    private void proxy(HttpServletRequest req, HttpServletResponse res, String uri) throws IOException {
        CurrentUser user = Auth.userOrNull();
        if (user == null) {
            error(res, 401, "NON_CONNECTE", "Connexion requise");
            return;
        }
        if (!state.usable()) {
            error(res, 403, "LICENCE", state.blockedReason());
            return;
        }
        String path = uri + (req.getQueryString() == null ? "" : "?" + req.getQueryString());
        HttpResponse<byte[]> r;
        try {
            r = central.forward(req.getMethod(), path, req.getContentType(), req.getInputStream().readAllBytes(), user.id());
        } catch (ApiException e) {
            error(res, e.status().value(), e.code(), e.getMessage());
            return;
        }
        if (r.statusCode() == 401) {
            // compte sans station (Admin, DAF…) ou licence refusée : pas de déconnexion de l'application locale
            error(res, 403, "INTERDIT", "Fonction en ligne réservée aux comptes de la station");
            return;
        }
        res.setStatus(r.statusCode());
        r.headers().firstValue("Content-Type").ifPresent(res::setContentType);
        r.headers().firstValue("Content-Disposition").ifPresent(v -> res.setHeader("Content-Disposition", v));
        res.getOutputStream().write(r.body());
    }

    private void error(HttpServletResponse res, int status, String code, String message) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        res.getOutputStream().write(json.writeValueAsBytes(Map.of("code", code, "message", message)));
    }
}
