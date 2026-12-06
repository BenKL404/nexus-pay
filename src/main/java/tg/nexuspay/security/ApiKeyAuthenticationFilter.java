package tg.nexuspay.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import tg.nexuspay.merchant.MerchantService;

/**
 * Lit {@code Authorization: Bearer <clé>} et, si la clé est valide, place le marchand dans le contexte
 * de sécurité de la requête.
 * <p>
 * Le filtre n'interdit rien lui-même : sans clé, ou avec une clé invalide, la requête continue sans
 * marchand authentifié, et ce sont les règles de {@link SecurityConfiguration} qui la refusent (401).
 * Une seule réponse pour « clé absente » et « clé invalide » : ne pas aider quelqu'un qui essaie des clés.
 * <p>
 * <b>Pas de {@code @Component}</b> : Spring Boot enregistre automatiquement tout bean {@code Filter}
 * comme filtre de la servlet, pour <em>toutes</em> les requêtes. Ajouté en plus à la chaîne de sécurité,
 * il s'exécuterait deux fois. Il est donc construit dans {@link SecurityConfiguration}.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final String PREFIXE = "Bearer ";

    private final MerchantService merchants;

    public ApiKeyAuthenticationFilter(MerchantService merchants) {
        this.merchants = merchants;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest requete, HttpServletResponse reponse, FilterChain suite)
            throws ServletException, IOException {
        String entete = requete.getHeader("Authorization");
        if (entete != null && entete.startsWith(PREFIXE)) {
            merchants.authentifier(entete.substring(PREFIXE.length()).strip()).ifPresent(m -> {
                var authentification = new UsernamePasswordAuthenticationToken(
                        new MerchantPrincipal(m.getId(), m.getName()), null,
                        List.of(new SimpleGrantedAuthority("ROLE_MERCHANT")));
                // Un contexte neuf plutôt que de modifier celui en place : recommandation de Spring Security,
                // pour éviter tout partage accidentel entre requêtes.
                SecurityContext contexte = SecurityContextHolder.createEmptyContext();
                contexte.setAuthentication(authentification);
                SecurityContextHolder.setContext(contexte);
            });
        }
        suite.doFilter(requete, reponse);
    }
}
