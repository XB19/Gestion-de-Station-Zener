package tg.zener.station.node;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Mode du serveur. « central » (par défaut) : l'application globale du réseau. « station » : l'application
 * d'une seule station, installée sur son PC avec sa propre base ; elle fonctionne sans connexion et se
 * synchronise avec le central (APP_MODE=station, STATION_CODE, LICENCE_KEY, CENTRAL_URL).
 */
@Component
public class NodeConfig {

    /** Copie statique du mode, pour les tâches planifiées qui ne tournent qu'au central (une seule configuration par JVM). */
    private static volatile boolean stationMode;
    private static volatile String stationPrefix = "";

    private final boolean station;
    private final String stationCode;
    private final String licenceKey;
    private final String centralUrl;
    private final String version;

    public NodeConfig(@Value("${app.mode:central}") String mode, @Value("${app.station.code:}") String stationCode,
                      @Value("${app.station.licence-key:}") String licenceKey, @Value("${app.station.central-url:}") String centralUrl,
                      @Value("${app.version:1.0.0}") String version) {
        this.station = "station".equalsIgnoreCase(mode.trim());
        this.stationCode = stationCode.trim();
        this.licenceKey = licenceKey.trim();
        this.centralUrl = centralUrl.trim().replaceAll("/+$", "");
        this.version = version;
        if (station && (this.stationCode.isEmpty() || this.licenceKey.isEmpty() || this.centralUrl.isEmpty())) {
            throw new IllegalStateException("Mode station : STATION_CODE, LICENCE_KEY et CENTRAL_URL sont obligatoires");
        }
        stationMode = station;
        stationPrefix = station ? this.stationCode.replace("-", "") + "-" : "";
    }

    /** Vrai dans une application station (tâches du réseau à ne pas lancer : licences, Club, contrôles, prix…). */
    public static boolean stationMode() {
        return stationMode;
    }

    /** Préfixe des numéros créés par une application station (ST001-), vide au central. */
    public static String stationPrefix() {
        return stationPrefix;
    }

    public boolean isStation() {
        return station;
    }

    public boolean isCentral() {
        return !station;
    }

    public String stationCode() {
        return stationCode;
    }

    public String licenceKey() {
        return licenceKey;
    }

    public String centralUrl() {
        return centralUrl;
    }

    public String version() {
        return version;
    }
}
