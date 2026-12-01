package tg.zener.station.node;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tg.zener.station.common.ApiException;

/**
 * Appels de l'application station vers le serveur central, authentifiés par la licence
 * (X-Station-Code, X-Licence-Key). Central injoignable : ApiException 503 « HORS_LIGNE ».
 */
@Component
public class CentralClient {

    public static final String OFFLINE = "HORS_LIGNE";

    private final NodeConfig node;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public CentralClient(NodeConfig node, ObjectMapper json) {
        this.node = node;
        this.json = json;
    }

    public JsonNode get(String path, Duration timeout) {
        return send(base(path, timeout).GET().build());
    }

    public JsonNode post(String path, Object body, Duration timeout) {
        try {
            return send(base(path, timeout).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private HttpRequest.Builder base(String path, Duration timeout) {
        return HttpRequest.newBuilder(URI.create(node.centralUrl() + path)).timeout(timeout)
                .header("X-Station-Code", node.stationCode()).header("X-Licence-Key", node.licenceKey())
                .header("X-App-Version", node.version()).header("Accept", "application/json");
    }

    private JsonNode send(HttpRequest req) {
        HttpResponse<String> res;
        try {
            res = http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            throw offline();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw offline();
        }
        JsonNode body;
        try {
            body = res.body() == null || res.body().isBlank() ? json.nullNode() : json.readTree(res.body());
        } catch (Exception e) {
            body = json.nullNode();
        }
        if (res.statusCode() >= 400) {
            HttpStatus status = HttpStatus.resolve(res.statusCode());
            String code = body.path("code").asText("CENTRAL");
            String message = body.path("message").asText("Erreur du serveur central (" + res.statusCode() + ")");
            throw new ApiException(status == null ? HttpStatus.BAD_GATEWAY : status, code, message);
        }
        return body;
    }

    /** Requête transmise telle quelle (fonctions en ligne de l'application station : cartes, recharges…). */
    public HttpResponse<byte[]> forward(String method, String pathAndQuery, String contentType, byte[] body, long actAs) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(node.centralUrl() + pathAndQuery)).timeout(Duration.ofSeconds(30))
                .header("X-Station-Code", node.stationCode()).header("X-Licence-Key", node.licenceKey())
                .header("X-Act-As", String.valueOf(actAs)).header("X-App-Version", node.version());
        if (contentType != null) {
            b.header("Content-Type", contentType);
        }
        b.method(method, body == null || body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (java.io.IOException e) {
            throw offline();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw offline();
        }
    }

    public static ApiException offline() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, OFFLINE,
                "Hors connexion : le serveur central est injoignable, cette opération n'est possible qu'en ligne");
    }
}
