package tg.nexuspay.api;

import jakarta.validation.ConstraintViolationException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.validation.method.ParameterValidationResult;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import tg.nexuspay.common.BusinessError;
import tg.nexuspay.common.BusinessError.IdempotencyKeyReused;
import tg.nexuspay.common.BusinessError.InvalidAmount;
import tg.nexuspay.common.BusinessError.InvalidTransition;
import tg.nexuspay.common.BusinessError.InvalidWebhook;
import tg.nexuspay.common.BusinessError.ProviderUnavailable;
import tg.nexuspay.common.BusinessError.WebhookStatusConflict;
import tg.nexuspay.common.BusinessException;
import tg.nexuspay.common.NotFoundException;
import tg.nexuspay.webhook.InvalidSignatureException;

/**
 * Toutes les erreurs sont renvoyées au format RFC 9457 (Problem Details) avec un code stable.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /**
     * Traduit chaque erreur métier en statut HTTP et en code stable.
     * <p>
     * <b>Pas de {@code default}</b>, et c'est tout l'intérêt : {@link BusinessError} étant scellée, le
     * compilateur vérifie que chaque type d'erreur a reçu un statut. Ajouter une erreur sans la
     * traiter ici est une erreur de compilation, plus un 422 silencieux.
     * <p>
     * Les codes renvoyés au client sont des chaînes figées, indépendantes des noms de classes Java :
     * renommer un record ne doit pas casser l'API des marchands.
     */
    @ExceptionHandler(BusinessException.class)
    public ProblemDetail business(BusinessException e) {
        BusinessError error = e.error();
        return switch (error) {
            case InvalidAmount a ->
                    problem(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_AMOUNT", error.message());
            case IdempotencyKeyReused k ->
                    problem(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED", error.message());
            case InvalidTransition t ->
                    problem(HttpStatus.CONFLICT, "INVALID_TRANSITION", error.message());
            case WebhookStatusConflict c ->
                    problem(HttpStatus.CONFLICT, "WEBHOOK_STATUS_CONFLICT", error.message());
            case InvalidWebhook w ->
                    problem(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK", error.message());
            // Avant ce chantier, ce cas tombait dans le default sans que personne l'ait décidé.
            // 422 est conservé pour ne pas changer le comportement de l'API ; un 503 serait
            // défendable si l'indisponibilité devient un jour temporaire (opérateur en panne).
            case ProviderUnavailable p ->
                    problem(HttpStatus.UNPROCESSABLE_ENTITY, "PROVIDER_UNAVAILABLE", error.message());
        };
    }

    @ExceptionHandler(NotFoundException.class)
    public ProblemDetail notFound(NotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(InvalidSignatureException.class)
    public ProblemDetail invalidSignature(InvalidSignatureException e) {
        return problem(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ProblemDetail invalidBody(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .collect(Collectors.joining(", "));
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", detail);
    }

    /**
     * Erreurs de validation d'une méthode de contrôleur.
     * <p>
     * <b>C'est le cas normal pour {@code POST /payments}</b>, pas une exception : dès qu'un paramètre
     * porte une contrainte (ici {@code @NotBlank @Size} sur l'en-tête {@code Idempotency-Key}), Spring
     * 6.1+ valide toute la méthode d'un bloc, corps {@code @Valid} compris, et lève cette exception au lieu
     * de {@link MethodArgumentNotValidException}. Jusqu'au chantier 7, elle répondait
     * « Paramètre invalide. » sans dire quel champ était en faute — pour toutes les erreurs de corps.
     * <p>
     * Deux sortes de résultats : {@link ParameterErrors} pour un objet validé champ par champ (le corps
     * JSON), et les erreurs directes d'un paramètre simple (l'en-tête).
     */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ProblemDetail invalidMethodArguments(HandlerMethodValidationException e) {
        List<String> erreurs = new ArrayList<>();
        for (ParameterValidationResult resultat : e.getParameterValidationResults()) {
            if (resultat instanceof ParameterErrors champs) {
                champs.getFieldErrors().forEach(f -> erreurs.add(f.getField() + " " + f.getDefaultMessage()));
                champs.getGlobalErrors().forEach(g -> erreurs.add(g.getDefaultMessage()));
            } else {
                String nom = nomDuParametre(resultat);
                resultat.getResolvableErrors().forEach(r -> erreurs.add(nom + " " + r.getDefaultMessage()));
            }
        }
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                erreurs.isEmpty() ? "Paramètre invalide." : String.join(", ", erreurs));
    }

    /** Pour un en-tête, son nom HTTP ({@code Idempotency-Key}) parle mieux au marchand que le nom Java. */
    private static String nomDuParametre(ParameterValidationResult resultat) {
        RequestHeader entete = resultat.getMethodParameter().getParameterAnnotation(RequestHeader.class);
        if (entete != null && !entete.value().isEmpty()) {
            return entete.value();
        }
        String nom = resultat.getMethodParameter().getParameterName();
        return nom != null ? nom : "paramètre";
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ProblemDetail invalidParameter(ConstraintViolationException e) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Paramètre invalide.");
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ProblemDetail missingHeader(MissingRequestHeaderException e) {
        return problem(HttpStatus.BAD_REQUEST, "MISSING_HEADER", "En-tête obligatoire manquant : " + e.getHeaderName());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ProblemDetail unreadable(HttpMessageNotReadableException e) {
        return problem(HttpStatus.BAD_REQUEST, "MALFORMED_JSON", "Corps de requête illisible.");
    }

    /**
     * Deux requêtes simultanées avec la même clé d'idempotence : la seconde est refusée, le client peut réessayer.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ProblemDetail conflict(DataIntegrityViolationException e) {
        return problem(HttpStatus.CONFLICT, "CONCURRENT_REQUEST",
                "Une requête identique est en cours de traitement. Réessayez dans un instant.");
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setProperty("code", code);
        return pd;
    }
}
