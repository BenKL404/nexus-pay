-- Webhooks signés reçus AVANT que leur référence opérateur soit connue (voir WebhookInbox).
-- Une seule notification en attente par référence : un rejeu identique est absorbé, une contradiction refusée.
CREATE TABLE webhook_inbox (
    provider           VARCHAR(16)  NOT NULL,
    provider_reference VARCHAR(64)  NOT NULL,
    status             VARCHAR(16)  NOT NULL,
    received_at        TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (provider, provider_reference)
);
