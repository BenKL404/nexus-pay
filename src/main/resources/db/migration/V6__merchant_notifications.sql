-- Notifications aux marchands : une ligne par changement de statut final d'un paiement.
-- Écrite dans la même transaction que ce changement ; envoyée ensuite par NotificationDispatcher.
CREATE TABLE merchant_notifications (
    -- Identifiant de l'événement, identique à chaque tentative : le marchand s'en sert pour ignorer un doublon.
    id              UUID          PRIMARY KEY,
    merchant_id     UUID          NOT NULL,
    payment_id      UUID          NOT NULL,
    event_type      VARCHAR(32)   NOT NULL,
    -- Corps JSON figé au moment de l'événement : chaque tentative envoie exactement les mêmes octets.
    payload         VARCHAR(4000) NOT NULL,
    status          VARCHAR(16)   NOT NULL,
    attempts        INT           NOT NULL,
    -- PENDING : prochaine tentative. IN_PROGRESS : fin du bail du worker.
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_error      VARCHAR(500),
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    delivered_at    TIMESTAMP WITH TIME ZONE,
    -- Un statut final n'arrive qu'une fois : au plus une notification par (paiement, type d'événement).
    CONSTRAINT uq_merchant_notifications_event UNIQUE (payment_id, event_type),
    CONSTRAINT fk_merchant_notifications_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT fk_merchant_notifications_payment FOREIGN KEY (payment_id) REFERENCES payments (id)
);

CREATE INDEX idx_merchant_notifications_due ON merchant_notifications (status, next_attempt_at);
