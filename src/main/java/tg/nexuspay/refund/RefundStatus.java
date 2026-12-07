package tg.nexuspay.refund;

/**
 * Cycle de vie d'un remboursement :
 * <pre>
 *   PENDING ──claim──▶ IN_PROGRESS ──accepté──▶ SUCCESS
 *      ▲                   │  └──refusé ou trop d'échecs──▶ FAILED
 *      └──échec temporaire─┘
 * </pre>
 * {@code IN_PROGRESS} est un état interne : l'API l'affiche {@code PENDING} ({@code RefundResponse}).
 */
public enum RefundStatus {
    PENDING,
    IN_PROGRESS,
    SUCCESS,
    FAILED;

    public boolean isFinal() {
        return this == SUCCESS || this == FAILED;
    }
}
