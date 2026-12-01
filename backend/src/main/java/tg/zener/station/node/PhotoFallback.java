package tg.zener.station.node;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tg.zener.station.employees.PhotoStore;

/**
 * Application station : une photo d'employé absente sur place (envoyée au central) est récupérée
 * au central à la première demande, puis gardée localement.
 */
@Component
public class PhotoFallback extends OncePerRequestFilter {

    private final NodeConfig node;
    private final PhotoStore photos;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public PhotoFallback(NodeConfig node, PhotoStore photos) {
        this.node = node;
        this.photos = photos;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        return node.isCentral() || !req.getRequestURI().startsWith("/files/photos/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String relative = req.getRequestURI().substring("/files/".length());
        Path target = photos.root().resolve(relative).normalize();
        if (target.startsWith(photos.root().resolve("photos")) && !Files.exists(target) && relative.matches("photos/[A-Za-z0-9._-]+")) {
            try {
                HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(node.centralUrl() + "/files/" + relative))
                        .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 200 && r.body().length > 0) {
                    Files.createDirectories(target.getParent());
                    Files.write(target, r.body());
                }
            } catch (IOException | InterruptedException e) {
                // hors connexion : l'image manquera jusqu'au retour du réseau
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        chain.doFilter(req, res);
    }
}
