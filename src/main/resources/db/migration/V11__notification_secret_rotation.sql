-- Renouvellement du secret de notification avec période de transition (issue #10) : pendant cette période,
-- chaque notification porte deux signatures, avec le nouveau secret et avec l'ancien.
-- V11 et non V10 : V10 (clés d'API multiples, issue #9) est livrée par une autre pull request, à fusionner avant.
ALTER TABLE merchants ADD COLUMN previous_notification_secret VARCHAR(100);
ALTER TABLE merchants ADD COLUMN previous_secret_expires_at TIMESTAMP WITH TIME ZONE;
