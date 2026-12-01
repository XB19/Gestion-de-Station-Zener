package tg.zener.station.node;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tg.zener.station.security.CurrentUser;

/**
 * Modules de l'application station. Le module « Exploitation » est toujours ouvert ; les autres sont
 * choisis dans la licence depuis l'application centrale. Un module fermé retire ses droits à tous les
 * comptes de la station (menus et boutons disparaissent, l'API refuse). Les droits du réseau
 * (stations, clients, points de vente, prix, paramètres, validations…) restent au central.
 */
public final class Modules {

    public record Module(String code, String label, String description, boolean core, boolean online, Set<String> rights) {}

    public static final List<Module> ALL = List.of(
            new Module("EXPLOITATION", "Exploitation de la station",
                    "Tableau de bord, postes et clôtures, ventes à la pompe et en boutique, équipe, rapports, journal", true, false,
                    Set.of("STATION_EXPLOITER", "VENTES_POMPE", "VENTES_BOUTIQUE", "CLOTURER_POSTE", "RAPPORTS", "TRANSACTIONS",
                            "EMPLOYES", "JOURNAL")),
            new Module("STOCKS", "Stocks et cuves", "Niveaux, achats, inventaires, jauges, réceptions de carburant, alertes", false, false,
                    Set.of("STOCKS")),
            new Module("APPROVISIONNEMENT", "Approvisionnement", "Commandes de carburant aux fournisseurs", false, false,
                    Set.of("APPROVISIONNEMENT")),
            new Module("CARTES", "Cartes", "Consultation des cartes, cartes des employés, flottes (en ligne seulement)", false, true,
                    Set.of("CARTES_GERER", "CARTES_ACTIVER", "CARTES_EMPLOYES", "FLOTTES")),
            new Module("RECHARGES", "Recharges", "Recharges unitaires, à distance et en masse (en ligne seulement)", false, true,
                    Set.of("RECHARGER")),
            new Module("LIVRAISONS", "Zen Mobility", "Commandes et livraisons de carburant (en ligne seulement)", false, true,
                    Set.of("LIVRAISONS", "LIVRER")),
            new Module("EXTRACTIONS", "Extractions", "Extractions des données de la station en CSV / Excel", false, false,
                    Set.of("EXTRACTIONS")));

    /** Droits réservés à l'application centrale. */
    public static final Set<String> NETWORK_ONLY = Set.of("STATIONS_GERER", "CLIENTS_LICENCES", "PDV_GERER", "PDV_VALIDER", "PDV_VENDRE",
            "PRIX", "PARAMETRES", "VALIDER_MONTANTS", "VALIDER_CARTES_ENTREPRISE", "CONTROLES", "AUDIT");

    private Modules() {}

    public static List<String> optionalCodes() {
        return ALL.stream().filter(m -> !m.core()).map(Module::code).toList();
    }

    /** Codes connus parmi ceux demandés (modules facultatifs seulement, sans doublon). */
    public static List<String> clean(Collection<String> codes) {
        Set<String> known = new HashSet<>(optionalCodes());
        return codes == null ? List.of() : codes.stream().map(String::trim).map(String::toUpperCase).filter(known::contains).distinct().toList();
    }

    /** Droits d'un compte utilisé depuis une application station : sans les droits du réseau ni ceux des modules fermés. */
    public static CurrentUser restrict(CurrentUser u, Collection<String> enabled) {
        Set<String> rights = new HashSet<>(u.rights());
        rights.removeAll(NETWORK_ONLY);
        for (Module m : ALL) {
            if (!m.core() && (enabled == null || !enabled.contains(m.code()))) {
                rights.removeAll(m.rights());
            }
        }
        return new CurrentUser(u.id(), u.name(), u.role(), u.stationId(), u.stationBound(), Set.copyOf(rights));
    }

    public static List<Map<String, Object>> describe(Collection<String> enabled) {
        return ALL.stream().map(m -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("code", m.code());
            r.put("label", m.label());
            r.put("description", m.description());
            r.put("core", m.core());
            r.put("online", m.online());
            r.put("enabled", m.core() || (enabled != null && enabled.contains(m.code())));
            return r;
        }).toList();
    }
}
