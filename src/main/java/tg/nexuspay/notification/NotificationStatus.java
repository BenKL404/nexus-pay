package tg.nexuspay.notification;

/** Même cycle de vie qu'une tâche d'outbox, avec DELIVERED pour une notification acceptée par le marchand. */
public enum NotificationStatus {
    PENDING,
    IN_PROGRESS,
    DELIVERED,
    FAILED
}
