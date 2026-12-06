package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tg.nexuspay.idempotency.IdempotencyRecord;
import tg.nexuspay.payment.Payment;
import tg.nexuspay.payment.PaymentStatus;
import tg.nexuspay.provider.ProviderCode;

/**
 * Chantier 2 — {@code equals} / {@code hashCode} sur une entité JPA.
 * <p>
 * Avant ce chantier, {@link Payment} n'avait aucun des deux : deux objets représentant la même ligne
 * en base étaient considérés différents. Tant qu'on ne met jamais de paiement dans un {@code HashSet} ou un
 * {@code HashMap}, ça ne se voit pas — puis ça se voit très mal.
 * <p>
 * La difficulté n'est pas d'écrire les deux méthodes : c'est de choisir <em>sur quoi</em> les baser.
 * Trois candidats, un seul correct ici :
 * <ol>
 *   <li>tous les champs — ce que génère l'IDE par défaut ;</li>
 *   <li>l'identifiant métier ({@code merchantReference}) ;</li>
 *   <li>l'identifiant technique ({@code id}).</li>
 * </ol>
 * Les tests ci-dessous éliminent les mauvaises réponses. Résultat vérifié en substituant chaque
 * candidat à la bonne version :
 * <ul>
 *   <li>tous les champs : échoue à {@code leHashCodeNeBougePasQuandLEtatChange},
 *       {@code onRetrouveLePaiementDansUnHashSetApresChangementDEtat} et
 *       {@code unProxyHibernateResteEgalALEntite} ;</li>
 *   <li>{@code merchantReference} : échoue à
 *       {@code deuxPaiementsDistinctsNeSontPasEgauxMemeAvecLesMemesDonnees} ;</li>
 *   <li>id comparé avec {@code getClass()} au lieu d'{@code instanceof} : échoue à
 *       {@code unProxyHibernateResteEgalALEntite}.</li>
 * </ul>
 */
class Exercice2IdentiteTest {

    private static final Clock HORLOGE = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), java.time.ZoneOffset.UTC);

    private static Payment unPaiement(String reference) {
        return Payment.create(java.util.UUID.fromString("11111111-1111-1111-1111-111111111111"), 5000, ProviderCode.TMONEY, "+22890123456", reference, HORLOGE);
    }

    /**
     * Simule ce que fait JPA : une seconde instance Java pour la même ligne en base
     * (deux transactions, deux {@code EntityManager}, deux objets).
     */
    private static Payment memeLigneEnBase(Payment source) throws Exception {
        Payment copie = unPaiement(source.getMerchantReference());
        Field id = Payment.class.getDeclaredField("id");
        id.setAccessible(true);
        id.set(copie, source.getId());
        return copie;
    }

    @Test
    void deuxInstancesDeLaMemeLigneSontEgales() throws Exception {
        Payment chargeEnLecture = unPaiement("CMD-1");
        Payment chargeAilleurs = memeLigneEnBase(chargeEnLecture);

        assertThat(chargeAilleurs).isEqualTo(chargeEnLecture);
        assertThat(chargeAilleurs.hashCode()).isEqualTo(chargeEnLecture.hashCode());
    }

    @Test
    void deuxPaiementsDistinctsNeSontPasEgauxMemeAvecLesMemesDonnees() {
        Payment a = unPaiement("CMD-1");
        Payment b = unPaiement("CMD-1");

        assertThat(a).isNotEqualTo(b);
    }

    /**
     * Le piège classique. Un {@code hashCode} qui dépend d'un champ mutable fait « disparaître »
     * l'objet du {@code HashSet} où il vient d'être rangé.
     */
    @Test
    void leHashCodeNeBougePasQuandLEtatChange() {
        Payment p = unPaiement("CMD-1");
        int avant = p.hashCode();

        p.attachProviderReference("TM-xyz", HORLOGE);
        p.complete(PaymentStatus.SUCCESS, HORLOGE);

        assertThat(p.hashCode()).isEqualTo(avant);
    }

    @Test
    void onRetrouveLePaiementDansUnHashSetApresChangementDEtat() {
        Payment p = unPaiement("CMD-1");
        Set<Payment> lot = new HashSet<>();
        lot.add(p);

        p.complete(PaymentStatus.FAILED, HORLOGE);

        assertThat(lot).contains(p);
        assertThat(lot.contains(p)).isTrue();
    }

    @Test
    void contratEqualsRespecte() throws Exception {
        Payment p = unPaiement("CMD-1");
        Payment memeLigne = memeLigneEnBase(p);

        assertThat(p).isEqualTo(p);                                  // réflexivité
        assertThat(p.equals(memeLigne) && memeLigne.equals(p)).isTrue(); // symétrie
        assertThat(p.equals(null)).isFalse();
        assertThat(p.equals("un paiement")).isFalse();
        assertThat(p.equals(UUID.randomUUID())).isFalse();
    }

    /**
     * Hibernate ne te rend pas toujours un {@code Payment} : avec le chargement paresseux, il rend
     * un proxy, c'est-à-dire une <em>sous-classe</em> générée. Un {@code equals} écrit avec
     * {@code getClass() != o.getClass()} rend une entité et son proxy inégaux.
     * <p>
     * Réponse B1 : {@code o instanceof Payment other} accepte les sous-classes, donc les proxies.
     * C'est sûr ici parce qu'aucune sous-classe « métier » de {@code Payment} n'existe : la seule
     * sous-classe possible est le proxy, qui représente la même ligne. Sur une hiérarchie où des
     * sous-classes ajoutent un état significatif, {@code instanceof} casserait la symétrie à son tour.
     * <p>
     * Réponse B2 : non, la solution ne vaut pas pour {@code AuditEvent} (id généré, {@code null} avant
     * insertion). On a choisi de ne pas lui donner d'{@code equals} du tout ; la justification est
     * dans la Javadoc de la classe.
     */
    @Test
    void unProxyHibernateResteEgalALEntite() throws Exception {
        Payment p = unPaiement("CMD-1");

        // Ce que fait Hibernate : une sous-classe anonyme. Le constructeur protégé sans argument
        // de Payment est accessible ici justement parce qu'on en hérite.
        Payment proxy = new Payment() { };
        Field id = Payment.class.getDeclaredField("id");
        id.setAccessible(true);
        id.set(proxy, p.getId());

        assertThat(p).isEqualTo(proxy);
        assertThat(proxy).isEqualTo(p);
    }

    // --- IdempotencyRecord : même règle, avec une clé naturelle -------------------------------

    @Test
    void deuxEnregistrementsDeLaMemeCleSontEgaux() {
        UUID paiement = UUID.randomUUID();
        IdempotencyRecord a = new IdempotencyRecord(tg.nexuspay.MarchandsDeTest.A, "cle-1", "hash", paiement, HORLOGE);
        IdempotencyRecord b = new IdempotencyRecord(tg.nexuspay.MarchandsDeTest.A, "cle-1", "hash", paiement, HORLOGE);

        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    void deuxClesDifferentesNeSontPasEgales() {
        UUID paiement = UUID.randomUUID();

        assertThat(new IdempotencyRecord(tg.nexuspay.MarchandsDeTest.A, "cle-1", "hash", paiement, HORLOGE))
                .isNotEqualTo(new IdempotencyRecord(tg.nexuspay.MarchandsDeTest.A, "cle-2", "hash", paiement, HORLOGE));
    }
}
