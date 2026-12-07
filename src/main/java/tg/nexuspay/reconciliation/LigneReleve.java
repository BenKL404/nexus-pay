package tg.nexuspay.reconciliation;

import java.time.Instant;
import tg.nexuspay.payment.PaymentStatus;

/**
 * Une opération du relevé d'un opérateur, réduite à ce que le rapprochement compare.
 * <p>
 * Si le relevé réel contient le numéro du payeur, ne pas l'ajouter ici sans {@code @Pii} et un {@code toString()}
 * masqué (voir {@code Exercice7PiiTest}) : ce record finit dans les journaux en cas d'erreur.
 *
 * @param providerReference référence de l'opération chez l'opérateur, celle que nous enregistrons dans le paiement
 * @param status            {@code SUCCESS} ou {@code FAILED} ; {@code PENDING} si l'opérateur la donne encore en cours
 * @param amount            montant en francs CFA
 * @param occurredAt        date de l'opération selon l'opérateur
 */
public record LigneReleve(String providerReference, PaymentStatus status, long amount, Instant occurredAt) {
}
