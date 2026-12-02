-- La jauge « en attente de validation client » compte les paiements PENDING par opérateur à chaque
-- collecte Prometheus (toutes les quelques secondes) : sans index, ce serait un parcours complet de la table.
CREATE INDEX idx_payments_status_provider ON payments (status, provider);
