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

    /** Nouvelle clé d'API, affichée une seule fois, et préfixe de l'ancienne pour que l'administrateur la reconnaisse. */
    public record NouvelleCle(Merchant marchand, String cleApi, String anciennePrefixe) {
    }

    private final MerchantRepository merchants;
    private final AuditService audit;
    private final Clock clock;

    public MerchantService(MerchantRepository merchants, AuditService audit, Clock clock) {
        this.merchants = merchants;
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
        Merchant m = Merchant.create(nom.strip(), Hashing.sha256Hex(cle), prefixe(cle), urlNotification, secret, clock);
        merchants.save(m);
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
     * Remplace la clé d'API d'un marchand, sans période de recouvrement : l'ancienne est refusée dès la
     * validation (le filtre d'authentification interroge la base à chaque requête). C'est la réponse à une
     * fuite. Le compte garde son état actif ou désactivé.
     */
    @Transactional
    public NouvelleCle renouvelerCle(UUID merchantId) {
        Merchant m = trouver(merchantId);
        String ancien = m.getApiKeyPrefix();
        String cle = PREFIXE_CLE + aleatoire();
        m.remplacerCle(Hashing.sha256Hex(cle), prefixe(cle));
        // Les préfixes ne sont pas secrets (8 caractères aléatoires sur 43) : ils servent à reconnaître une clé.
        audit.record("MERCHANT_API_KEY_RENEWED", null, "merchant=" + merchantId + " clé " + ancien + "… remplacée par "
                + m.getApiKeyPrefix() + "…");
        return new NouvelleCle(m, cle, ancien);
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
        return merchants.findByApiKeyHashAndActiveTrue(Hashing.sha256Hex(cleApi));
    }

    /** 32 octets aléatoires (256 bits), en Base64 sans caractère spécial pour une URL ou un en-tête. */
    private static String aleatoire() {
        byte[] octets = new byte[32];
        ALEA.nextBytes(octets);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(octets);
    }
}
