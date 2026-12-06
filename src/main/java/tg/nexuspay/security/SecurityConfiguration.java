package tg.nexuspay.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import tg.nexuspay.merchant.MerchantService;

/**
 * Qui a le droit d'appeler quoi.
 * <ul>
 *   <li>{@code /api/v1/payments/**} : marchand authentifié par clé d'API ;</li>
 *   <li>{@code /api/v1/webhooks/**} : ouvert — les opérateurs s'authentifient par la signature HMAC du
 *       corps, vérifiée par {@code WebhookService}, pas par une clé d'API ;</li>
 *   <li>tout le reste (supervision sur son port dédié, pages d'erreur) : ouvert. La supervision est
 *       protégée par son port, réservé au réseau interne.</li>
 * </ul>
 * API sans état : pas de session ni de cookie, donc pas de protection CSRF à maintenir (CSRF exploite
 * un cookie que le navigateur envoie tout seul ; une clé d'API dans un en-tête ne l'est jamais).
 * <p>
 * {@code @ConditionalOnWebApplication} : la commande de création de marchand démarre l'application
 * sans serveur web ; la configuration de sécurité web n'y a pas de sens.
 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfiguration {

    @Bean
    @Order(1)
    SecurityFilterChain api(HttpSecurity http, MerchantService merchants, ObjectMapper json) throws Exception {
        http.securityMatcher("/api/**")
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/v1/webhooks/**").permitAll()
                        .anyRequest().hasRole("MERCHANT"))
                .addFilterBefore(new ApiKeyAuthenticationFilter(merchants), AnonymousAuthenticationFilter.class)
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(nonAuthentifie(json))
                        .accessDeniedHandler((req, rep, ex) -> ecrire(rep, json, HttpStatus.FORBIDDEN, "FORBIDDEN",
                                "Accès refusé.", req.getRequestURI())));
        return http.build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain reste(HttpSecurity http) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a.anyRequest().permitAll());
        return http.build();
    }

    /** 401 au format RFC 9457, comme toutes les autres erreurs de l'API. */
    private static AuthenticationEntryPoint nonAuthentifie(ObjectMapper json) {
        return (requete, reponse, exception) -> {
            reponse.setHeader("WWW-Authenticate", "Bearer");
            ecrire(reponse, json, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED",
                    "Clé d'API absente ou invalide. En-tête attendu : Authorization: Bearer <clé>.",
                    requete.getRequestURI());
        };
    }

    private static void ecrire(jakarta.servlet.http.HttpServletResponse reponse, ObjectMapper json, HttpStatus statut,
                               String code, String detail, String chemin) throws java.io.IOException {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(statut, detail);
        pd.setInstance(java.net.URI.create(chemin));
        pd.setProperty("code", code);
        reponse.setStatus(statut.value());
        // Même Content-Type que les autres erreurs de l'API, sans « ;charset=UTF-8 » : Jackson écrit en
        // UTF-8, l'encodage par défaut de JSON, sur le flux d'octets.
        reponse.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(reponse.getOutputStream(), pd);
    }
}
