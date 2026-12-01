package tg.nexuspay.exercices;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Une horloge dont le test décide de l'heure.
 * <p>
 * Le JDK fournit déjà {@link Clock#fixed} et {@link Clock#offset}, mais aucune des deux ne convient :
 * {@code fixed} est figée pour de bon, et {@code offset} renvoie un <em>nouvel</em> objet, que le code
 * ayant déjà reçu l'ancienne référence ne verra jamais. Ce qu'il faut ici, c'est qu'une référence
 * <em>déjà distribuée</em> voie le temps avancer :
 * <pre>
 *   TestClock horloge = TestClock.at(Instant.parse("2026-12-01T10:00:00Z"));
 *   Payment p = Payment.create(5000, TMONEY, "+22890123456", "CMD-1", horloge);
 *   horloge.avance(Duration.ofMinutes(5));   // p voit les 5 minutes
 * </pre>
 * <p>
 * La Javadoc de {@link Clock} recommande des implémentations immuables et sûres entre threads.
 * Cette classe est délibérément mutable : c'est un double de test, utilisé dans un seul thread.
 * Le jour où une horloge devra être partagée entre plusieurs threads, le champ {@code maintenant}
 * devra devenir {@code volatile} — sinon rien ne garantit qu'un thread voie l'écriture d'un autre.
 */
public final class TestClock extends Clock {

    /** Pas {@code final} : c'est tout l'intérêt de la classe. */
    private Instant maintenant;

    /** {@code final} : la zone d'une horloge donnée ne change jamais. {@code withZone} en crée une autre. */
    private final ZoneId zone;

    private TestClock(Instant maintenant, ZoneId zone) {
        this.maintenant = maintenant;
        this.zone = zone;
    }

    /**
     * Fabrique statique plutôt que constructeur public : elle porte un nom qui se lit
     * ({@code TestClock.at(T0)}), et elle épargne à l'appelant un paramètre de fuseau dont il n'a
     * rien à faire dans un test.
     */
    public static TestClock at(Instant depart) {
        return new TestClock(depart, ZoneOffset.UTC);
    }

    @Override
    public Instant instant() {
        return maintenant;
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    /**
     * Renvoie une <em>nouvelle</em> horloge. Modifier {@code this} violerait le contrat de
     * {@link Clock#withZone(ZoneId)} — et serait de toute façon impossible, {@code zone} étant final.
     */
    @Override
    public Clock withZone(ZoneId autreZone) {
        return new TestClock(maintenant, autreZone);
    }

    /**
     * Avance le temps. Seule mutation autorisée.
     * <p>
     * Une durée négative est refusée : aucun scénario métier ne fait remonter l'heure, donc un appel
     * négatif est un bug dans le test, et un test qui mentit silencieusement ne vaut rien.
     */
    public void avance(Duration duree) {
        if (duree.isNegative()) {
            throw new IllegalArgumentException("Le temps n'avance pas à reculons : " + duree);
        }
        // Instant est immuable : plus() renvoie un nouvel objet, il faut réaffecter le champ.
        this.maintenant = this.maintenant.plus(duree);
    }
}
