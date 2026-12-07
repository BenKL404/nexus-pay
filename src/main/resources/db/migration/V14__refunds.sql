-- Remboursements, totaux ou partiels, d'un paiement SUCCESS (voir RefundService).
-- La ligne porte aussi l'état de l'envoi à l'opérateur, sur le modèle de outbox_tasks : ses transitions passent
-- uniquement par des UPDATE conditionnels (RefundRepository), jamais par l'entité chargée puis sauvegardée.
CREATE TABLE refunds (
    id                 UUID         PRIMARY KEY,
    payment_id         UUID         NOT NULL REFERENCES payments (id),
    merchant_id        UUID         NOT NULL REFERENCES merchants (id),
    amount             BIGINT       NOT NULL,
    reason             VARCHAR(140),
    -- Idempotence : une clé par marchand, propre aux remboursements.
    idempotency_key    VARCHAR(100) NOT NULL,
    request_hash       VARCHAR(64)  NOT NULL,
    -- PENDING, IN_PROGRESS (appel opérateur en cours), SUCCESS, FAILED.
    status             VARCHAR(16)  NOT NULL,
    attempts           INT          NOT NULL,
    -- PENDING : prochaine tentative. IN_PROGRESS : fin du bail du worker qui la traite.
    next_attempt_at    TIMESTAMP WITH TIME ZONE NOT NULL,
    last_error         VARCHAR(500),
    provider_reference VARCHAR(64),
    created_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at       TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_refunds_idempotency UNIQUE (merchant_id, idempotency_key)
);

CREATE INDEX idx_refunds_due ON refunds (status, next_attempt_at);
CREATE INDEX idx_refunds_payment ON refunds (payment_id);

-- Notifications : plusieurs remboursements par paiement, donc plusieurs « refund.succeeded » pour un même
-- paiement. L'unicité porte désormais sur le sujet de l'événement (le paiement, ou le remboursement).
ALTER TABLE merchant_notifications ADD COLUMN subject_id UUID;
UPDATE merchant_notifications SET subject_id = payment_id;
ALTER TABLE merchant_notifications ALTER COLUMN subject_id SET NOT NULL;
ALTER TABLE merchant_notifications DROP CONSTRAINT uq_merchant_notifications_event;
ALTER TABLE merchant_notifications ADD CONSTRAINT uq_merchant_notifications_event UNIQUE (subject_id, event_type);
