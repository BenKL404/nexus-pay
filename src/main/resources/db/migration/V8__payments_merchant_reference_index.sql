-- Recherche d'un paiement par la référence de commande du marchand (GET /api/v1/payments?merchantReference=…).
CREATE INDEX idx_payments_merchant_reference ON payments (merchant_id, merchant_reference);
