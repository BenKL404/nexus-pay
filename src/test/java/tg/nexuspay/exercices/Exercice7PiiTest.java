package tg.nexuspay.exercices;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import tg.nexuspay.api.CreatePaymentRequest;
import tg.nexuspay.common.Pii;
import tg.nexuspay.common.PiiMasking;
import tg.nexuspay.provider.ProviderCode;

/**
 * Chantier 7 — annotation {@code @Pii}, lue par réflexion pour masquer les données personnelles.
 */
class Exercice7PiiTest {

    private static final String TELEPHONE = "+22890123456";

    @Test
    void leNumeroDuPayeurNApparaitPasEnClair() {
        CreatePaymentRequest requete = new CreatePaymentRequest(5000L, ProviderCode.TMONEY, TELEPHONE, "CMD-1");

        assertThat(requete.toString())
                .isEqualTo("CreatePaymentRequest[amount=5000, provider=TMONEY, payerPhone=**********56, merchantReference=CMD-1]")
                .doesNotContain("90123456");
    }

    /** Un record privé : ses accesseurs ne sont pas accessibles depuis {@code PiiMasking} sans setAccessible. */
    private record Client(String nom, @Pii String email, @Pii String telephone) {
        @Override
        public String toString() {
            return PiiMasking.toString(this);
        }
    }

    @Test
    void fonctionneAussiSurUnRecordPriveEtLesValeursCourtesOuNulles() {
        assertThat(new Client("Ama", "a@b", null).toString())
                .isEqualTo("Client[nom=Ama, email=*@b, telephone=null]");
        assertThat(new Client("Kofi", "ab", "7").toString())
                .isEqualTo("Client[nom=Kofi, email=**, telephone=*]");
    }

    // --- Pourquoi @Retention(RUNTIME) -----------------------------------------------------------

    /** La même annotation que {@code @Pii}, mais avec la rétention par défaut, {@code CLASS}. */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.RECORD_COMPONENT)
    @interface PiiInvisible {
    }

    private record AvecRetentionClass(@PiiInvisible String telephone) {
    }

    /**
     * {@code CLASS} garde l'annotation dans le fichier {@code .class}, mais la JVM ne la charge pas :
     * la réflexion ne la voit pas. C'est l'erreur la plus fréquente avec une annotation maison — le code
     * compile, et le mécanisme ne se déclenche jamais.
     */
    @Test
    void uneAnnotationSansRetentionRuntimeEstInvisibleALaReflexion() {
        RecordComponent rc = AvecRetentionClass.class.getRecordComponents()[0];

        assertThat(rc.isAnnotationPresent(PiiInvisible.class)).isFalse();
        assertThat(CreatePaymentRequest.class.getRecordComponents()[2].isAnnotationPresent(Pii.class)).isTrue();
    }

    // --- Garde-fou d'architecture ---------------------------------------------------------------

    private static final Pattern NOM_SENSIBLE = Pattern.compile("(?i).*(phone|telephone|msisdn|email).*");

    /** Tous les records du code de production (le paquet des exercices est exclu : il contient des tests). */
    private static List<Class<?>> recordsDeProduction() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition definition) {
                return true; // par défaut, Spring ne retient que les classes concrètes « indépendantes »
            }
        };
        scanner.addIncludeFilter(new AssignableTypeFilter(Record.class));

        List<Class<?>> records = new ArrayList<>();
        for (BeanDefinition d : scanner.findCandidateComponents("tg.nexuspay")) {
            if (!d.getBeanClassName().startsWith("tg.nexuspay.exercices.")) {
                records.add(Class.forName(d.getBeanClassName()));
            }
        }
        return records;
    }

    /**
     * Le piège d'un test qui parcourt du code : si le scan ne trouve rien, la boucle ne vérifie rien et
     * le test passe. Ce test-ci échoue si le scan ne voit pas les records qu'on sait exister.
     */
    @Test
    void leScanTrouveBienLesRecords() throws Exception {
        assertThat(recordsDeProduction())
                .contains(CreatePaymentRequest.class)
                .hasSizeGreaterThan(10);
    }

    /**
     * Tout composant de record dont le nom évoque une donnée personnelle doit porter {@code @Pii}, et
     * le {@code toString()} d'un record qui en porte ne doit pas l'afficher.
     * <p>
     * <b>Pourquoi un test de comportement.</b> Une première version vérifiait seulement que le record
     * <em>déclarait</em> un {@code toString()}. Elle passait toujours : pour un record, javac écrit
     * réellement une méthode {@code toString()} dans le {@code .class}, que {@code getDeclaredMethods()}
     * trouve qu'on l'ait écrite ou non. Le sabotage « retirer le toString redéfini » l'a révélé. Ce test
     * construit donc chaque record concerné, avec une valeur sentinelle, et regarde ce qui s'affiche.
     */
    @Test
    void aucunRecordNExposeDeDonneePersonnelle() throws Exception {
        List<String> fautes = new ArrayList<>();
        int verifies = 0;
        for (Class<?> type : recordsDeProduction()) {
            RecordComponent[] composants = type.getRecordComponents();
            for (RecordComponent rc : composants) {
                if (NOM_SENSIBLE.matcher(rc.getName()).matches() && !rc.isAnnotationPresent(Pii.class)) {
                    fautes.add(type.getName() + "." + rc.getName() + " : @Pii manquante");
                }
            }
            if (Arrays.stream(composants).anyMatch(rc -> rc.isAnnotationPresent(Pii.class))) {
                verifies++;
                String affiche = instancier(type, composants).toString();
                if (affiche.contains(CHIFFRES_SENTINELLE)) {
                    fautes.add(type.getName() + " : toString() affiche une donnée @Pii en clair : " + affiche);
                }
            }
        }
        assertThat(verifies).as("records @Pii réellement vérifiés").isPositive();
        assertThat(fautes).as("données personnelles exposées").isEmpty();
    }

    private static final String CHIFFRES_SENTINELLE = "98765432";

    /**
     * Construit un record par son constructeur canonique : sentinelle dans les {@code String}
     * <em>{@code @Pii}</em>, valeur neutre partout ailleurs ({@code "x"}, {@code 0}, {@code false},
     * {@code null}). Mettre la sentinelle dans tous les {@code String} donnait un faux positif : un champ
     * ordinaire comme {@code merchantReference} l'affichait, légitimement.
     */
    private static Object instancier(Class<?> type, RecordComponent[] composants) throws Exception {
        Class<?>[] types = Arrays.stream(composants).map(RecordComponent::getType).toArray(Class<?>[]::new);
        Object[] valeurs = new Object[composants.length];
        for (int i = 0; i < composants.length; i++) {
            Class<?> t = types[i];
            boolean pii = composants[i].isAnnotationPresent(Pii.class);
            valeurs[i] = t == String.class ? (pii ? "+228" + CHIFFRES_SENTINELLE + "10" : "x")
                    : t == long.class ? 0L
                    : t == int.class ? 0
                    : t == boolean.class ? false
                    : null;
        }
        var constructeur = type.getDeclaredConstructor(types);
        constructeur.setAccessible(true);
        return constructeur.newInstance(valeurs);
    }
}
