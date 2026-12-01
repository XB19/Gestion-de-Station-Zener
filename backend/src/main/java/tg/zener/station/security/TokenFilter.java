package tg.zener.station.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lit le jeton « Authorization: Bearer … ». Pour le flux temps réel (/api/live), qu'EventSource
 * ne peut pas accompagner d'en-tête, le jeton est accepté dans le paramètre access_token.
 */
@Component
public class TokenFilter extends OncePerRequestFilter {

    private final JwtService jwt;
    private final UserLoader users;
    private final tg.zener.station.common.Db db;
    private final tg.zener.station.node.NodeConfig node;
    private final tg.zener.station.sync.StationLicences licences;

    public TokenFilter(JwtService jwt, UserLoader users, tg.zener.station.common.Db db, tg.zener.station.node.NodeConfig node,
                       tg.zener.station.sync.StationLicences licences) {
        this.jwt = jwt;
        this.users = users;
        this.db = db;
        this.node = node;
        this.licences = licences;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String token = null;
        String header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            token = header.substring(7).trim();
        } else if (req.getRequestURI().startsWith("/api/live")) {
            token = req.getParameter("access_token");
        }
        if (token != null) {
            JwtService.Token t = jwt.read(token);
            Long id = t == null ? null : t.employeeId();
            if (t != null && t.sessionId() != null) {
                // session révoquée (déconnexion, révocation par l'Admin) : jeton refusé ; sinon dernière activité (au plus toutes les 5 min)
                int alive = db.update("""
                        \sUPDATE auth_session SET last_seen_at = CASE WHEN last_seen_at < now() - interval '5 minutes' THEN now() ELSE last_seen_at END
                        WHERE id = :s AND revoked_at IS NULL AND expires_at > now()""", tg.zener.station.common.Db.p("s", t.sessionId()));
                if (alive == 0) {
                    id = null;
                } else {
                    req.setAttribute(tg.zener.station.common.RequestInfo.SESSION_ATTR, t.sessionId());
                }
            }
            CurrentUser user = id == null ? null : users.load(id);
            authenticate(user);
        } else if (req.getHeader("X-Act-As") != null && req.getHeader("X-Licence-Key") != null) {
            authenticate(actAs(req));
        }
        chain.doFilter(req, res);
    }

    private static void authenticate(CurrentUser user) {
        if (user != null) {
            var auth = new UsernamePasswordAuthenticationToken(user, null,
                    user.rights().stream().map(SimpleGrantedAuthority::new).toList());
            SecurityContextHolder.getContext().setAuthentication(auth);
        }
    }

    /**
     * Au central : requête transmise par une application station (cartes, recharges… en ligne) au nom d'un employé
     * de cette station, déjà authentifié par l'application. Licence valide exigée ; droits limités aux modules de la licence.
     */
    private CurrentUser actAs(HttpServletRequest req) {
        if (node.isStation()) {
            return null;
        }
        try {
            java.util.Map<String, Object> l = licences.authenticate(req.getHeader("X-Station-Code"), req.getHeader("X-Licence-Key"), true);
            CurrentUser u = users.load(Long.parseLong(req.getHeader("X-Act-As").trim()));
            if (u == null || u.stationId() == null || u.stationId() != ((Number) l.get("stationId")).longValue()) {
                return null;
            }
            return tg.zener.station.node.Modules.restrict(u, tg.zener.station.sync.StationLicences.modules(l));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
