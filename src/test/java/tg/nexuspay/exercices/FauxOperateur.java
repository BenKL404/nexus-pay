package tg.nexuspay.exercices;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Un faux opérateur Mobile Money, sur un vrai port, pour tester le client HTTP sans réseau.
 * <p>
 * Construit sur {@code com.sun.net.httpserver}, livré avec le JDK : aucune dépendance à ajouter.
 * Chaque requête reçue est enregistrée, et le comportement se programme <em>par paiement</em> (clé
 * {@code Idempotency-Key}), pour que des tests partageant le serveur ne se gênent pas.
 */
public final class FauxOperateur implements AutoCloseable {

    /** Ce que le faux opérateur fait d'une requête. */
    @FunctionalInterface
    public interface Comportement {
        void repondre(HttpExchange echange) throws IOException, InterruptedException;
    }

    /** Une requête telle que reçue. */
    public record Requete(String methode, String chemin, Map<String, List<String>> entetes, String corps) {
        public String entete(String nom) {
            return entetes.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(nom))
                    .map(e -> e.getValue().getFirst())
                    .findFirst().orElse(null);
        }
    }

    private final HttpServer serveur;
    private final ConcurrentLinkedQueue<Requete> recues = new ConcurrentLinkedQueue<>();
    private final Map<String, Comportement> parCle = new ConcurrentHashMap<>();
    private volatile Comportement parDefaut = accepte("REF-DEFAUT");

    public FauxOperateur() throws IOException {
        serveur = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // Un thread virtuel par requête : un comportement « lent » ne bloque pas les autres requêtes.
        serveur.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        serveur.createContext("/", echange -> {
            String corps = new String(echange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Requete requete = new Requete(echange.getRequestMethod(), echange.getRequestURI().getPath(),
                    Map.copyOf(echange.getRequestHeaders()), corps);
            recues.add(requete);
            String cle = requete.entete("Idempotency-Key");
            Comportement c = cle == null ? parDefaut : parCle.getOrDefault(cle, parDefaut);
            try {
                c.repondre(echange);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                // Le client a coupé la connexion : attendu dans les tests de délai.
            } finally {
                echange.close();
            }
        });
        serveur.start();
    }

    public URI url() {
        return URI.create("http://127.0.0.1:" + serveur.getAddress().getPort());
    }

    public void parDefaut(Comportement c) {
        parDefaut = c;
    }

    public void pour(String idempotencyKey, Comportement c) {
        parCle.put(idempotencyKey, c);
    }

    public List<Requete> recuesPour(String idempotencyKey) {
        return recues.stream().filter(r -> idempotencyKey.equals(r.entete("Idempotency-Key"))).toList();
    }

    @Override
    public void close() {
        serveur.stop(0);
    }

    // --- Comportements ---------------------------------------------------------------------------

    public static Comportement accepte(String reference) {
        return repond(201, "{\"reference\":\"" + reference + "\"}");
    }

    public static Comportement repond(int statut, String corps) {
        return e -> {
            byte[] octets = corps.getBytes(StandardCharsets.UTF_8);
            e.getResponseHeaders().add("Content-Type", "application/json");
            e.sendResponseHeaders(statut, octets.length == 0 ? -1 : octets.length);
            if (octets.length > 0) {
                e.getResponseBody().write(octets);
            }
        };
    }

    /** Ne répond rien pendant {@code ms}, puis accepte. */
    public static Comportement silencieux(long ms) {
        return e -> {
            Thread.sleep(ms);
            accepte("TROP-TARD").repondre(e);
        };
    }

    /**
     * Envoie les en-têtes tout de suite, puis le corps un octet à la fois, toutes les {@code pasMs}
     * millisecondes : jamais assez de silence pour déclencher {@code HttpRequest.timeout}.
     * Compte les octets réellement écrits avant que le client coupe.
     */
    public static Comportement goutteAGoutte(int octets, long pasMs, AtomicInteger ecrits) {
        return e -> {
            e.sendResponseHeaders(200, 0); // 0 = longueur inconnue, transfert par morceaux
            OutputStream sortie = e.getResponseBody();
            for (int i = 0; i < octets; i++) {
                sortie.write(' ');
                sortie.flush();
                ecrits.incrementAndGet();
                Thread.sleep(pasMs);
            }
        };
    }
}
