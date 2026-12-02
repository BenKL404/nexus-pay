package tg.nexuspay.outbox;

/**
 * Cycle de vie d'une tâche d'outbox.
 * <pre>
 *   PENDING ──claim──▶ IN_PROGRESS ──succès──▶ DONE
 *      ▲                   │
 *      └──échec, reprise───┤
 *                          └──trop d'échecs──▶ FAILED
 * </pre>
 * Une tâche {@code IN_PROGRESS} dont le bail a expiré redevient réclamable : c'est ce qui rattrape
 * un worker mort en cours de traitement.
 */
public enum OutboxStatus {
    PENDING,
    IN_PROGRESS,
    DONE,
    FAILED
}
