-- Annulation d'un paiement PENDING par le marchand : date d'annulation (NULL si le paiement n'a pas été annulé).
ALTER TABLE payments ADD COLUMN cancelled_at TIMESTAMP WITH TIME ZONE;
