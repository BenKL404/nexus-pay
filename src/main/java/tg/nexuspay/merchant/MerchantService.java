package tg.nexuspay.merchant;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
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

    private final MerchantRepository merchants;
    private final Clock clock;

    public MerchantService(MerchantRepository merchants, Clock clock) {
        this.merchants = merchants;
        this.clock = clock;
    }

    @Transactional
    public NouveauMarchand creer(String nom, String urlNotification) {
        if (nom == null || nom.isBlank() || nom.length() > 100) {
            throw new IllegalArgumentException("Le nom du marchand doit faire de 1 à 100 caractères.");
        }
        if (urlNotification != null && !urlNotification.isBlank()) {
            URI url = URI.create(urlNotification);
            if (!"https".equals(url.getScheme()) && !"http".equals(url.getScheme()) || url.getHost() == null) {
                throw new IllegalArgumentException("L'URL de notification doit être une URL http(s) complète.");
            }
        } else {
            urlNotification = null;
        }
        String cle = PREFIXE_CLE + aleatoire();
        String secret = PREFIXE_SECRET + aleatoire();
        Merchant m = Merchant.create(nom.strip(), Hashing.sha256Hex(cle), cle.substring(0, PREFIXE_CLE.length() + 8),
                urlNotification, secret, clock);
        merchants.save(m);
        return new NouveauMarchand(m, cle, secret);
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
