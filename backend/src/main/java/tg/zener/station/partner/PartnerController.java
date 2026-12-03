package tg.zener.station.partner;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tg.zener.station.cards.CardEvents;
import tg.zener.station.cards.CardIssuer;
import tg.zener.station.cards.CardService;
import tg.zener.station.cards.ClubService;
import tg.zener.station.common.ApiException;
import tg.zener.station.common.Db;
import tg.zener.station.journal.Journal;
import tg.zener.station.recharges.RechargeService;
import tg.zener.station.security.CurrentUser;

/**
 * API partenaire (serveur à serveur) pour ZenFamili, l'application client du groupe : les ZenCards restent ici.
 * Authentifiée par la clé X-Partner-Key (variable PARTNER_KEY ; vide = API désactivée). Les opérations ont pour
 * opérateur le compte technique SYS-ZENFAMILI (V19).
 */
@RestController
@RequestMapping("/api/partner")
public class PartnerController {

    private final Db db;
    private final CardService cards;
    private final CardIssuer issuer;
    private final ClubService club;
    private final RechargeService recharges;
    private final CardEvents events;
    private final Journal journal;
    private final PasswordEncoder encoder;
    private final byte[] key;

    public PartnerController(Db db, CardService cards, CardIssuer issuer, @org.springframework.context.annotation.Lazy ClubService club,
                             RechargeService recharges, CardEvents events, Journal journal, PasswordEncoder encoder,
                             @Value("${app.partner.key:}") String key) {
        this.db = db;
        this.cards = cards;
        this.issuer = issuer;
        this.club = club;
        this.recharges = recharges;
        this.events = events;
        this.journal = journal;
        this.encoder = encoder;
        this.key = key.isBlank() ? null : key.getBytes(StandardCharsets.UTF_8);
    }

    private CurrentUser operator(String header) {
        if (key == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PARTENAIRE", "API partenaire désactivée");
        }
        if (header == null || !MessageDigest.isEqual(key, header.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "PARTENAIRE", "Clé partenaire invalide");
        }
        Long id = db.value("SELECT id FROM employee WHERE matricule = 'SYS-ZENFAMILI'", Map.of(), Long.class);
        return new CurrentUser(id, "ZenFamili", "COMPTABLE", null, false, Set.of());
    }

    private static final String CARD = """
            \sSELECT c.id, c.number, c.type_code, ct.label AS type_label, c.status, c.balance, c.expires_on, c.club_until,
                   h.name AS holder_name, c.pin_hash IS NOT NULL AS pin_set,
                   CASE c.status WHEN 'ACTIVE' THEN 'Active' WHEN 'BLOQUEE' THEN 'Bloquée' WHEN 'INACTIVE' THEN 'Inactive'
                                 WHEN 'A_ACTIVER' THEN 'À activer' ELSE 'En stock' END AS status_label
            FROM card c JOIN card_type ct ON ct.code = c.type_code LEFT JOIN holder h ON h.id = c.holder_id""";

    private Map<String, Object> card(String number) {
        Map<String, Object> c = db.require(CARD + " WHERE c.number = :n", Db.p("n", CardService.normalize(number)), "Carte introuvable");
        c.put("numberFormatted", CardService.format((String) c.get("number")));
        c.remove("id");
        return c;
    }

    /** Types de carte vendus au public, avec prix et dépôt initial (carte Club). */
    @GetMapping("/card-types")
    public List<Map<String, Object>> cardTypes(@RequestHeader(value = "X-Partner-Key", required = false) String k) {
        operator(k);
        List<Map<String, Object>> types = db.list("SELECT code, label, price FROM card_type WHERE sold_to_public ORDER BY sort");
        types.forEach(t -> t.put("deposit", "CLUB".equals(t.get("code")) ? club.initialDeposit() : 0L));
        return types;
    }

    public record Verify(@NotBlank String number, @NotBlank String pin) {}

    /** Vérifie qu'une carte et son PIN vont ensemble (liaison d'une carte à un compte ZenFamili). */
    @PostMapping("/cards/verify")
    public Map<String, Object> verify(@RequestHeader(value = "X-Partner-Key", required = false) String k, @Valid @RequestBody Verify f) {
        operator(k);
        Map<String, Object> c = db.require(CARD + " WHERE c.number = :n", Db.p("n", CardService.normalize(f.number())), "Carte introuvable");
        String hash = db.value("SELECT pin_hash FROM card WHERE id = :id", Db.p("id", c.get("id")), String.class);
        if (hash == null || !encoder.matches(f.pin(), hash)) {
            throw ApiException.refused("PIN_INCORRECT", "Numéro de carte ou code PIN incorrect");
        }
        return card(f.number());
    }

    @GetMapping("/cards/{number}")
    public Map<String, Object> get(@RequestHeader(value = "X-Partner-Key", required = false) String k, @PathVariable String number) {
        operator(k);
        return card(number);
    }

    @GetMapping("/cards/{number}/movements")
    public List<Map<String, Object>> movements(@RequestHeader(value = "X-Partner-Key", required = false) String k, @PathVariable String number,
                                               @RequestParam(defaultValue = "30") int limit) {
        operator(k);
        return db.list("""
                \sSELECT cm.id, cm.at, cm.kind, cm.amount, cm.balance_after, cm.detail, s.short_name AS station, cm.sale_uuid
                FROM card_movement cm JOIN card c ON c.id = cm.card_id LEFT JOIN station s ON s.id = cm.station_id
                WHERE c.number = :n ORDER BY cm.at DESC, cm.id DESC LIMIT :l""",
                Db.p("n", CardService.normalize(number), "l", Math.max(1, Math.min(limit, 200))));
    }

    public record Charge(@NotNull UUID uuid, @Positive long amount, @NotBlank String pin, @NotBlank String description) {}

    /** Débit (achat, commande, paiement par QR) : contrôle complet de la carte, idempotent par uuid. */
    @PostMapping("/cards/{number}/charge")
    public Map<String, Object> charge(@RequestHeader(value = "X-Partner-Key", required = false) String k, @PathVariable String number,
                                      @Valid @RequestBody Charge f) {
        operator(k);
        return cards.chargeExternal(number, f.pin(), f.amount(), "ZenFamili · " + f.description(), f.uuid());
    }

    public record Refund(@NotNull UUID uuid, @NotNull UUID original, String reason) {}

    @PostMapping("/cards/{number}/refund")
    public Map<String, Object> refund(@RequestHeader(value = "X-Partner-Key", required = false) String k, @PathVariable String number,
                                      @Valid @RequestBody Refund f) {
        operator(k);
        return cards.refundExternal(number, f.original(), f.uuid(), f.reason() == null ? "ZenFamili" : "ZenFamili · " + f.reason());
    }

    public record Credit(@Positive long amount, @NotBlank String paymentRef) {}

    /**
     * Recharge payée en mobile money dans ZenFamili (recharge « à distance ») ; au-dessus du palier, elle attend la validation
     * du DAF comme toute recharge. Idempotente par la référence du paiement.
     */
    @PostMapping("/cards/{number}/credit")
    public Map<String, Object> credit(@RequestHeader(value = "X-Partner-Key", required = false) String k, @PathVariable String number,
                                      @Valid @RequestBody Credit f) {
        CurrentUser op = operator(k);
        Map<String, Object> done = db.one("""
                \sSELECT r.ref, r.amount, r.status FROM recharge r JOIN card c ON c.id = r.card_id
                WHERE c.number = :n AND r.payment_ref = :r""", Db.p("n", CardService.normalize(number), "r", f.paymentRef()));
        if (done != null) {
            done.put("duplicate", true);
            return done;
        }
        Map<String, Object> r = recharges.recharge(new RechargeService.Request(number, f.amount(), "DISTANCE", "MOBILE_MONEY",
                f.paymentRef(), null, null), op);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ref", r.get("ref"));
        out.put("amount", r.get("amount"));
        out.put("status", r.get("status"));
        return out;
    }

    public record Holder(@NotBlank String name, String phone, String email, String idDocType, String idDocNumber) {}

    public record Issue(@NotBlank String cardNumber, @NotBlank String typeCode, @NotNull @Valid Holder holder, Long deposit, String paymentRef) {}

    /**
     * Carte commandée dans ZenFamili, remise au point de retrait : une carte activée du stock est attribuée au titulaire
     * (dépôt initial crédité pour une carte Club). Le titulaire choisit ensuite son PIN dans l'application.
     */
    @PostMapping("/cards/issue")
    @Transactional
    public Map<String, Object> issue(@RequestHeader(value = "X-Partner-Key", required = false) String k, @Valid @RequestBody Issue f) {
        CurrentUser op = operator(k);
        if (!List.of("CLASSIQUE", "CLUB").contains(f.typeCode())) {
            throw new ApiException("Type de carte non vendu au public : " + f.typeCode());
        }
        Holder h = f.holder();
        long holderId = db.insert("""
                \sINSERT INTO holder (kind, name, profile, id_doc_type, id_doc_number, phone, email)
                VALUES ('PARTICULIER', :n, 'GRAND_PUBLIC', :dt, :dn, :ph, :e)""",
                Db.p("n", h.name().trim(), "dt", h.idDocType(), "dn", h.idDocNumber(), "ph", h.phone(), "e", h.email()));
        long cardId = issuer.issue(f.cardNumber(), f.typeCode(), null, holderId, null, op.id(), null);
        if ("CLUB".equals(f.typeCode())) {
            club.join(cardId, f.deposit() == null ? club.initialDeposit() : f.deposit(), "MOBILE_MONEY", f.paymentRef(), op, null, null);
        }
        events.recordAs(op.id(), cardId, CardEvents.EMISSION, "Commande ZenFamili · " + h.name().trim(), null, null);
        journal.logAs(op.id(), "CARTE_ATTRIBUEE", Journal.VENTES_CARTES, "Carte commandée dans ZenFamili remise",
                CardService.mask(CardService.normalize(f.cardNumber())) + " · " + h.name().trim(), null, null, null);
        return card(f.cardNumber());
    }

    public record Pin(@NotBlank String pin, String currentPin) {}

    /** Choix du PIN dans l'application (premier PIN, ou changement avec l'ancien). */
    @PostMapping("/cards/{number}/pin")
    public Map<String, Object> pin(@RequestHeader(value = "X-Partner-Key", required = false) String k, @PathVariable String number,
                                   @Valid @RequestBody Pin f) {
        CurrentUser op = operator(k);
        if (!f.pin().matches("\\d{4}")) {
            throw new ApiException("Le code PIN compte 4 chiffres");
        }
        Map<String, Object> c = db.require("SELECT id, pin_hash FROM card WHERE number = :n", Db.p("n", CardService.normalize(number)),
                "Carte introuvable");
        String hash = (String) c.get("pinHash");
        if (hash != null && (f.currentPin() == null || !encoder.matches(f.currentPin(), hash))) {
            throw ApiException.refused("PIN_INCORRECT", "Code PIN actuel incorrect");
        }
        db.update("UPDATE card SET pin_hash = :h WHERE id = :id", Db.p("id", c.get("id"), "h", encoder.encode(f.pin())));
        events.recordAs(op.id(), ((Number) c.get("id")).longValue(), CardEvents.PIN, "PIN choisi dans ZenFamili", null, null);
        return card(number);
    }
}
