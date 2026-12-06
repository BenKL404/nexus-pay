-- Marchands de test, présents dans toutes les bases de test (H2 et PostgreSQL).
-- Ce fichier est dans src/test : il n'existe pas dans le jar de production.
-- Clés en clair dans tg.nexuspay.MarchandsDeTest ; ici, seulement leur empreinte SHA-256, comme en production.
INSERT INTO merchants (id, name, api_key_hash, api_key_prefix, notification_url, notification_secret, active, created_at) VALUES
    ('11111111-1111-1111-1111-111111111111', 'Marchand de test A', 'd86a3b01ed34a5a0fc358fc63e5f74426148eecd96ace67b856f69d9f7b031f2', 'np_test_mar', NULL, 'whsec_test_A', TRUE, TIMESTAMP WITH TIME ZONE '2026-12-01 00:00:00+00'),
    ('22222222-2222-2222-2222-222222222222', 'Marchand de test B', '160f0821952bf986398a44ea7fc292e65b890941226a99afa6b03b0e009f50ee', 'np_test_mar', NULL, 'whsec_test_B', TRUE, TIMESTAMP WITH TIME ZONE '2026-12-01 00:00:00+00'),
    ('33333333-3333-3333-3333-333333333333', 'Marchand de test C (désactivé)', '70432891e36993e3966c889cc5cb4ebdff705c394792b36c093a4129f85554d6', 'np_test_mar', NULL, 'whsec_test_C', FALSE, TIMESTAMP WITH TIME ZONE '2026-12-01 00:00:00+00');
