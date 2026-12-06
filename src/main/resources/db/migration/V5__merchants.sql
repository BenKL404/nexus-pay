-- Comptes marchands. La clé d'API n'est jamais stockée : seulement son empreinte SHA-256.
CREATE TABLE merchants (
    id                  UUID         PRIMARY KEY,
    name                VARCHAR(100) NOT NULL,
    api_key_hash        VARCHAR(64)  NOT NULL UNIQUE,
    -- Début de la clé (« np_1a2b3c4d »), pour la reconnaître dans un échange avec le marchand.
    api_key_prefix      VARCHAR(16)  NOT NULL,
    -- Pour les notifications au marchand (pull request suivante).
    notification_url    VARCHAR(500),
    notification_secret VARCHAR(100) NOT NULL,
    active              BOOLEAN      NOT NULL,
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL
);

-- Chaque paiement appartient à un marchand. Nullable uniquement pour les paiements créés avant les comptes.
ALTER TABLE payments ADD COLUMN merchant_id UUID;
ALTER TABLE payments ADD CONSTRAINT fk_payments_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id);
CREATE INDEX idx_payments_merchant ON payments (merchant_id);

-- L'idempotence devient propre à chaque marchand : clé primaire (marchand, clé).
-- On ne modifie pas la clé primaire existante (syntaxes différentes entre H2 et PostgreSQL) :
-- l'ancienne table est conservée sous un autre nom, pour l'historique, et une nouvelle est créée.
ALTER TABLE idempotency_records RENAME TO idempotency_records_legacy;

CREATE TABLE idempotency_records (
    merchant_id     UUID         NOT NULL,
    idempotency_key VARCHAR(100) NOT NULL,
    request_hash    VARCHAR(64)  NOT NULL,
    payment_id      UUID         NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
    -- Nom explicite : sur PostgreSQL, le renommage de table ne renomme pas l'index de l'ancienne clé
    -- primaire, qui garde le nom par défaut « idempotency_records_pkey ». Le reprendre ferait échouer
    -- la migration.
    CONSTRAINT pk_idempotency_records_merchant PRIMARY KEY (merchant_id, idempotency_key),
    CONSTRAINT fk_idempotency_merchant FOREIGN KEY (merchant_id) REFERENCES merchants (id),
    CONSTRAINT fk_idempotency_payment FOREIGN KEY (payment_id) REFERENCES payments (id)
);
