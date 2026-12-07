package tg.nexuspay.merchant;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tg.nexuspay.audit.AuditService;
import tg.nexuspay.common.Hashing;

/**
 * Création des comptes marchands et vérification des clés d'API.
 */
@Service
public class MerchantService {

    /** Préfixe des clés d'API : reconnaissable par les outils qui détectent les secrets publiés par erreur. */
    static final String PREFIXE_CLE = "np_";
    static final String PREFIXE_SECRET = "whsec_";

    /**
     * {@link SecureRandom} et non {@code Random} : une clé d'API doit être imprévisible.
     * {@code Random} est un générateur déterministe ; qui observe quelques valeurs peut prédire les suivantes.
     */
    private static final SecureRandom ALEA = new SecureRandom();

    /**
     * Ce que l'administrateur doit transmettre au marchand. La clé et le secret ne sont affichés qu'ici,
     * une seule fois : seule l'empreinte de la clé est conservée.
     */
    public record NouveauMarchand(Merchant marchand, String cleApi, String secretNotification) {
    }

    /** Plus longue période pendant laquelle l'ancienne et la nouvelle clé fonctionnent ensemble. */
    public static final java.time.Duration RECOUVREMENT_MAX = java.time.Duration.ofDays(30);

    /**
     * Nouvelle clé d'API, affichée une seule fois, et anciennes clés encore valides au moment du renouvellement,
     * avec la date jusqu'à laquelle elles restent acceptées ({@code finAnciennes}).
     */
    public record NouvelleCle(Merchant marchand, String cleApi, java.util.List<String> anciensPrefixes,
                              java.time.Instant finAnciennes) {
    }

    private final MerchantRepository merchants;
    private final MerchantApiKeyRepository cles;
    private final AuditService audit;
    private final Clock clock;

    public MerchantService(MerchantRepository merchants, MerchantApiKeyRepository cles, AuditService audit, Clock clock) {
        this.merchants = merchants;
        this.cles = cles;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional
    public NouveauMarchand creer(String nom, String urlNotification) {
        if (nom == null || nom.isBlank() || nom.length() > 100) {
            throw new IllegalArgumentException("Le nom du marchand doit faire de 1 à 100 caractères.");
        }
        if (urlNotification != null && !urlNotification.isBlank()) {
            verifierUrl(urlNotification);
        } else {
            urlNotification = null;
        }
        String cle = PREFIXE_CLE + aleatoire();
        String secret = PREFIXE_SECRET + aleatoire();
        Merchant m = Merchant.create(nom.strip(), urlNotification, secret, clock);
        merchants.save(m);
        cles.save(new MerchantApiKey(m.getId(), Hashing.sha256Hex(cle), prefixe(cle), clock.instant()));
        return new NouveauMarchand(m, cle, secret);
    }

    /**
     * Change l'URL de notification d'un marchand. Les notifications encore en attente de reprise partiront
     * vers la nouvelle URL : {@code NotificationDispatcher} la relit à chaque envoi.
     * <p>
     * L'audit ne garde que l'hôte des deux URL : une URL peut contenir un jeton (chemin ou paramètre) que le
     * marchand utilise pour authentifier nos appels.
     */
    @Transactional
    public Merchant changerUrlNotification(UUID merchantId, String urlNotification) {
        if (urlNotification == null || urlNotification.isBlank()) {
            throw new IllegalArgumentException("La nouvelle URL de notification est obligatoire.");
        }
        URI nouvelle = verifierUrl(urlNotification);
        Merchant m = trouver(merchantId);
        String ancienHote = m.getNotificationUrl() == null ? "(aucune)" : URI.create(m.getNotificationUrl()).getHost();
        m.changerUrlNotification(urlNotification);
        audit.record("MERCHANT_NOTIFICATION_URL_CHANGED", null,
                "merchant=" + merchantId + " hôte " + ancienHote + " -> " + nouvelle.getHost());
        return m;
    }

    /**
     * Active ou désactive un compte. Désactivé, le marchand reçoit {@code 401} sur toute requête, comme avec une
     * clé invalide. Ses paiements en cours continuent d'être traités et notifiés : les clients ont pu être
     * débités. Renvoie {@code false} si le compte était déjà dans cet état (rien n'est alors audité).
     */
    @Transactional
    public boolean activer(UUID merchantId, boolean actif) {
        Merchant m = trouver(merchantId);
        if (m.isActive() == actif) {
            return false;
        }
        m.activer(actif);
        audit.record(actif ? "MERCHANT_REACTIVATED" : "MERCHANT_DEACTIVATED", null, "merchant=" + merchantId);
        return true;
    }

    /**
     * Donne au marchand une nouvelle clé d'API. Les clés encore valides le restent pendant {@code recouvrement},
     * puis sont refusées :
     * <ul>
     *   <li>{@code Duration.ZERO} : refusées dès la validation (le filtre d'authentification interroge la base
     *       à chaque requête). C'est la réponse à une fuite ;</li>
     *   <li>une durée positive (au plus {@link #RECOUVREMENT_MAX}) : rotation planifiée, le marchand déploie la
     *       nouvelle clé sans interruption.</li>
     * </ul>
     * Une ancienne clé n'est jamais prolongée : si elle expirait déjà plus tôt, elle garde sa date. Le compte
     * garde son état actif ou désactivé.
     */
    @Transactional
    public NouvelleCle renouvelerCle(UUID merchantId, java.time.Duration recouvrement) {
        if (recouvrement == null || recouvrement.isNegative() || recouvrement.compareTo(RECOUVREMENT_MAX) > 0) {
            throw new IllegalArgumentException("La période de recouvrement doit être comprise entre 0 et "
                    + RECOUVREMENT_MAX.toDays() + " jours : " + recouvrement);
        }
        Merchant m = trouver(merchantId);
        java.time.Instant maintenant = clock.instant();
        java.time.Instant fin = maintenant.plus(recouvrement);
        java.util.List<String> anciennes = cles.clesValides(merchantId, maintenant).stream()
                .map(MerchantApiKey::getKeyPrefix).toList();
        cles.expirerAuPlusTard(merchantId, fin);
        String cle = PREFIXE_CLE + aleatoire();
        cles.save(new MerchantApiKey(merchantId, Hashing.sha256Hex(cle), prefixe(cle), maintenant));
        // Les préfixes ne sont pas secrets (8 caractères aléatoires sur 43) : ils servent à reconnaître une clé.
        audit.record("MERCHANT_API_KEY_RENEWED", null, "merchant=" + merchantId + " nouvelle clé " + prefixe(cle)
                + "… ; anciennes " + anciennes.stream().map(p -> p + "…").toList() + " valides jusqu'au " + fin);
        return new NouvelleCle(m, cle, anciennes, fin);
    }

    /** Plus longue période pendant laquelle l'ancien et le nouveau secret de notification signent ensemble. */
    public static final java.time.Duration TRANSITION_SECRET_MAX = java.time.Duration.ofDays(30);

    /** Nouveau secret, affiché une seule fois, et date jusqu'à laquelle l'ancien signe encore ({@code null} : plus du tout). */
    public record NouveauSecret(Merchant marchand, String secret, java.time.Instant finAncien) {
    }

    /**
     * Remplace le secret de notification. Pendant {@code transition}, chaque notification porte deux signatures
     * ({@code v1=<nouveau>,v1=<ancien>}) : le marchand met son secret à jour quand il veut dans cette période,
     * sans refuser une seule notification. {@code Duration.ZERO} : l'ancien secret ne signe plus rien (fuite).
     * S'applique aussi aux notifications en attente de reprise : le secret est relu à chaque envoi.
     */
    @Transactional
    public NouveauSecret renouvelerSecret(UUID merchantId, java.time.Duration transition) {
        if (transition == null || transition.isNegative() || transition.compareTo(TRANSITION_SECRET_MAX) > 0) {
            throw new IllegalArgumentException("La période de transition doit être comprise entre 0 et "
                    + TRANSITION_SECRET_MAX.toDays() + " jours : " + transition);
        }
        Merchant m = trouver(merchantId);
        java.time.Instant fin = transition.isZero() ? null : clock.instant().plus(transition);
        String secret = PREFIXE_SECRET + aleatoire();
        m.remplacerSecret(secret, fin);
        audit.record("MERCHANT_NOTIFICATION_SECRET_RENEWED", null, "merchant=" + merchantId
                + (fin == null ? " ancien secret abandonné aussitôt" : " ancien secret signe aussi jusqu'au " + fin));
        return new NouveauSecret(m, secret, fin);
    }

    private Merchant trouver(UUID merchantId) {
        return merchants.findById(merchantId)
                .orElseThrow(() -> new IllegalArgumentException("Aucun marchand avec l'identifiant " + merchantId + "."));
    }

    private static String prefixe(String cle) {
        return cle.substring(0, PREFIXE_CLE.length() + 8);
    }

    private static URI verifierUrl(String urlNotification) {
        URI url;
        try {
            url = URI.create(urlNotification);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("L'URL de notification doit être une URL http(s) complète.");
        }
        if (!"https".equals(url.getScheme()) && !"http".equals(url.getScheme()) || url.getHost() == null) {
            throw new IllegalArgumentException("L'URL de notification doit être une URL http(s) complète.");
        }
        if (urlNotification.length() > 500) {
            throw new IllegalArgumentException("L'URL de notification ne doit pas dépasser 500 caractères.");
        }
        return url;
    }

    /** Marchand actif correspondant à une clé d'API présentée, si elle est valide. */
    @Transactional(readOnly = true)
    public Optional<Merchant> authentifier(String cleApi) {
        if (cleApi == null || !cleApi.startsWith(PREFIXE_CLE)) {
            return Optional.empty();
        }
        return cles.marchandActifPourCle(Hashing.sha256Hex(cleApi), clock.instant());
    }

    /** 32 octets aléatoires (256 bits), en Base64 sans caractère spécial pour une URL ou un en-tête. */
    private static String aleatoire() {
        byte[] octets = new byte[32];
        ALEA.nextBytes(octets);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(octets);
    }
}
