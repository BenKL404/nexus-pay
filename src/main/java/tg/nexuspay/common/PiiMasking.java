package tg.nexuspay.common;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.StringJoiner;

/**
 * Produit le {@code toString()} d'un record en masquant ses composants {@link Pii}.
 * <p>
 * Usage, dans le record : {@code @Override public String toString() { return PiiMasking.toString(this); }}
 * <p>
 * Le format reproduit celui que Java génère ({@code Nom[a=1, b=2]}), mais une valeur {@code @Pii} n'en
 * garde que ses deux derniers caractères : {@code payerPhone=**********56}. Assez pour qu'un agent de
 * support recoupe avec le client, trop peu pour identifier quelqu'un.
 * <p>
 * <b>Réflexion et coût.</b> Lire les composants d'une classe, leurs annotations et leurs accesseurs
 * coûte cher, et n'a besoin d'être fait qu'une fois par classe. {@link ClassValue} est fait pour ça :
 * un cache attaché à chaque {@code Class}, calculé à la première demande. Contrairement à une
 * {@code ConcurrentHashMap<Class<?>, ...>} statique, il n'empêche pas le ramasse-miettes de libérer une
 * classe déchargée (ce qui compte dans un serveur d'applications qui recharge du code).
 */
public final class PiiMasking {

    private static final int VISIBLES = 2;

    /** Ce qu'on retient d'un composant, une fois pour toutes. */
    private record Composant(String nom, Method accesseur, boolean pii) {
    }

    private static final ClassValue<List<Composant>> COMPOSANTS = new ClassValue<>() {
        @Override
        protected List<Composant> computeValue(Class<?> type) {
            return Arrays.stream(type.getRecordComponents())
                    .map(PiiMasking::decrire)
                    .toList();
        }
    };

    private PiiMasking() {
    }

    private static Composant decrire(RecordComponent rc) {
        Method accesseur = rc.getAccessor();
        // Un record imbriqué non public a des accesseurs inaccessibles depuis ce paquet.
        // setAccessible lève cette barrière ; fait ici une seule fois, et non à chaque appel.
        accesseur.setAccessible(true);
        return new Composant(rc.getName(), accesseur, rc.isAnnotationPresent(Pii.class));
    }

    public static String toString(Record record) {
        Class<?> type = record.getClass();
        StringJoiner sortie = new StringJoiner(", ", type.getSimpleName() + "[", "]");
        for (Composant c : COMPOSANTS.get(type)) {
            Object valeur = lire(c, record);
            sortie.add(c.nom() + "=" + (c.pii() ? masquer(valeur) : valeur));
        }
        return sortie.toString();
    }

    static String masquer(Object valeur) {
        if (valeur == null) {
            return "null";
        }
        String s = valeur.toString();
        if (s.length() <= VISIBLES) {
            return "*".repeat(s.length());
        }
        return "*".repeat(s.length() - VISIBLES) + s.substring(s.length() - VISIBLES);
    }

    private static Object lire(Composant c, Record record) {
        try {
            return c.accesseur().invoke(record);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Accesseur inaccessible : " + c.nom(), e);
        } catch (InvocationTargetException e) {
            // Un accesseur redéfini qui lève une exception : on la relaie telle quelle.
            if (e.getCause() instanceof RuntimeException r) {
                throw r;
            }
            throw new IllegalStateException(e.getCause());
        }
    }
}
