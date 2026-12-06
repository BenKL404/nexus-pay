-- Expiration des paiements restés PENDING : date d'expiration (NULL si le paiement n'a pas expiré).
ALTER TABLE payments ADD COLUMN expired_at TIMESTAMP WITH TIME ZONE;

-- La recherche des paiements à expirer filtre sur le statut et la date de création, à chaque passage.
CREATE INDEX idx_payments_status_created ON payments (status, created_at);
