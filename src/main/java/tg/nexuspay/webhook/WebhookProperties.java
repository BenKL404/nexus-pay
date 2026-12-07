package tg.nexuspay.webhook;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;
import tg.nexuspay.provider.ProviderCode;

/**
 * Secrets partagés avec chaque opérateur pour signer les notifications (webhooks), et limite de taille
 * de leur corps.
 * <p>
 * En production, les secrets viennent de variables d'environnement, jamais du code. Les valeurs de
 * développement de {@code application.yml} sont publiques (dans le dépôt) : quiconque les connaît peut
 * forger un webhook {@code SUCCESS} et faire passer un paiement pour encaissé. L'application <b>refuse donc
 * de démarrer</b> avec un secret de développement ou trop court, sauf si
 * {@code nexuspay.webhooks.allow-dev-secrets} est vrai (développement local, tests, mode commande).
 *
 * @param maxBodySize     taille maximale du corps d'un webhook ; au-delà, {@code 413} sans lire la suite
 * @param allowDevSecrets accepte les secrets de développement ou courts ; jamais en production
 */
@ConfigurationProperties(prefix = "nexuspay.webhooks")
public record WebhookProperties(String tmoneySecret,
                                String floozSecret,
                                @DefaultValue("16KB") DataSize maxBodySize,
                                @DefaultValue("false") boolean allowDevSecrets) {

    /** Longueur minimale d'un secret de production : 32 caractères, soit 256 bits en hexadécimal. */
    public static final int LONGUEUR_MIN = 32;

    /** Secrets écrits dans {@code application.yml}, donc publics. */
    static final Set<String> SECRETS_DE_DEVELOPPEMENT = Set.of("dev-tmoney-secret", "dev-flooz-secret");

    /** Vérification au démarrage, comme {@code NotificationProperties}. */
    public WebhookProperties {
        for (ProviderCode code : ProviderCode.values()) {
            verifierSecret(code, choisir(code, tmoneySecret, floozSecret), allowDevSecrets);
        }
        if (maxBodySize.toBytes() < 1 || maxBodySize.toBytes() > Integer.MAX_VALUE - 1) {
            throw new IllegalArgumentException("nexuspay.webhooks.max-body-size invalide : " + maxBodySize);
        }
    }

    public String secretFor(ProviderCode code) {
        return choisir(code, tmoneySecret, floozSecret);
    }

    /** Taille maximale en octets, sous forme d'{@code int} (vérifiée au démarrage). */
    public int maxBodyBytes() {
        return (int) maxBodySize.toBytes();
    }

    private static String choisir(ProviderCode code, String tmoney, String flooz) {
        return switch (code) {
            case TMONEY -> tmoney;
            case FLOOZ -> flooz;
        };
    }

    /** Le message nomme la variable d'environnement, jamais la valeur reçue. */
    private static void verifierSecret(ProviderCode code, String secret, boolean allowDevSecrets) {
        String variable = code.name() + "_WEBHOOK_SECRET";
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("Secret de webhook " + code + " absent : définir " + variable);
        }
        if (allowDevSecrets) {
            return;
        }
        if (SECRETS_DE_DEVELOPPEMENT.contains(secret)) {
            throw new IllegalArgumentException("Secret de webhook " + code + " de développement (public) : définir "
                    + variable + ", ou nexuspay.webhooks.allow-dev-secrets=true hors production");
        }
        if (secret.length() < LONGUEUR_MIN) {
            throw new IllegalArgumentException("Secret de webhook " + code + " trop court (moins de " + LONGUEUR_MIN
                    + " caractères) : définir " + variable + " avec, par exemple, openssl rand -hex 32");
        }
    }
}
