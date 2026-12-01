-- Outbox : une tâche « initier le paiement chez l'opérateur » par paiement.
-- Écrite dans la même transaction que le paiement ; exécutée ensuite, hors transaction, par le dispatcher.
CREATE TABLE outbox_tasks (
    payment_id      UUID         PRIMARY KEY REFERENCES payments (id),
    status          VARCHAR(16)  NOT NULL,
    attempts        INT          NOT NULL,
    -- PENDING : date de la prochaine tentative. IN_PROGRESS : fin du bail du worker qui la traite.
    next_attempt_at TIMESTAMP WITH TIME ZONE NOT NULL,
    last_error      VARCHAR(500),
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_outbox_tasks_due ON outbox_tasks (status, next_attempt_at);
