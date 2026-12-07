# Nexus Pay

[![CI](https://github.com/BenKL404/nexus-pay/actions/workflows/ci.yml/badge.svg)](https://github.com/BenKL404/nexus-pay/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange)
![Spring Boot 3.5](https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F)
![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-336791)

Passerelle d'agrégation de paiements **Mobile Money** pour le Togo (T-Money, Flooz).
Un marchand intègre une seule API ; Nexus Pay route le paiement vers le bon opérateur et suit son statut jusqu'au bout.

Le projet met l'accent sur ce qu'on attend d'un système de paiement en banque : **ne jamais débiter deux fois, ne jamais perdre une trace, ne jamais faire confiance à une notification non signée**.

## Ce qui est en place

| Garantie | Comment |
|---|---|
| Accès cloisonné | Chaque marchand s'authentifie par une clé d'API (seule son empreinte SHA-256 est stockée) et ne voit que ses propres paiements ; ceux des autres répondent 404. |
| Marchand notifié | À l'issue de chaque paiement, un `POST` signé (HMAC-SHA256 sur l'horodatage et le corps, secret propre au marchand) part vers son URL, avec reprise automatique et identifiant d'événement stable pour ignorer les doublons. |
| Pas de double débit | En-tête `Idempotency-Key` obligatoire. La même requête rejouée renvoie le même paiement ; la même clé avec un autre contenu est refusée (422). Deux requêtes simultanées : la clé primaire en base fait échouer la seconde (409). |
| Notifications authentiques | Les webhooks des opérateurs sont signés en HMAC-SHA256 sur le corps brut, comparés en temps constant. Signature invalide : 401. |
| Statuts cohérents | `PENDING → SUCCESS / FAILED`, et un statut final ne change plus. Un webhook rejoué est ignoré ; un webhook contradictoire est refusé (409). |
| Montants exacts | Francs CFA (XOF) sans centimes, stockés en entier : aucune erreur d'arrondi. |
| Traçabilité | Journal d'audit en ajout seul, écrit dans la même transaction que l'opération. |
| Appels opérateur fiables | Pattern outbox : la demande est enregistrée avec le paiement, puis envoyée à l'opérateur hors transaction, avec reprise automatique (backoff exponentiel) et abandon après 5 échecs. |
| Erreurs lisibles | Format RFC 9457 (Problem Details) avec un `code` stable. |
| Concurrence | Verrouillage optimiste (`@Version`) sur les paiements. |

## Stack

Java 21 · Spring Boot 3.5 · Spring Data JPA · PostgreSQL 16 · Flyway · JUnit 5 / MockMvc · GitHub Actions

## Démarrer

```bash
docker compose up -d          # PostgreSQL, Prometheus (localhost:9090), Grafana (localhost:3000)
SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run   # API :8080, supervision :8081
./mvnw verify                 # tests : H2 en mémoire, plus PostgreSQL 16 via Docker (ignorés sans Docker)
```

Si le port 5432 est déjà pris : `NEXUSPAY_DB_PORT=5436 docker compose up -d` (ou un autre port libre), puis lancer l'application avec `DB_URL=jdbc:postgresql://localhost:5436/nexuspay`.

Le profil `dev` ([application-dev.yml](src/main/resources/application-dev.yml)) assouplit trois contrôles, **jamais en production** :

- il fournit et autorise le mot de passe de base de données de `docker-compose.yml`, `nexuspay`, donc public. Sans lui, il n'y a pas de mot de passe par défaut (`DB_PASSWORD`), et l'application refuse de démarrer si `DB_PASSWORD` vaut `nexuspay` ;
- il autorise les secrets de webhook de développement, écrits dans `application.yml` et donc publics. Sans lui, l'application refuse de démarrer tant que `TMONEY_WEBHOOK_SECRET` et `FLOOZ_WEBHOOK_SECRET` ne sont pas définis (32 caractères au moins, par exemple `openssl rand -hex 32`) : avec les secrets publics, n'importe qui peut forger un webhook `SUCCESS` ;
- il autorise les URL de notification en `http` ou vers une adresse interne (`127.0.0.1`…). Sans lui, seules les URL `https` vers une adresse publique sont acceptées, à l'enregistrement comme à chaque envoi : sinon une URL de notification pourrait viser un service interne.

Créer un compte marchand (affiche sa clé d'API, une seule fois) :

```bash
./mvnw -q package -DskipTests
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --creer-marchand="Ma boutique" [--url-notification=https://…]
```

Les commandes se connectent à la base : en local, préfixez-les par `SPRING_PROFILES_ACTIVE=dev` (mot de passe de `docker-compose.yml`, URL de notification `http://127.0.0.1:8090/…` acceptée) ; en production, elles lisent les mêmes variables que l'application (`DB_URL`, `DB_USER`, `DB_PASSWORD`).

Renouveler la clé d'API d'un compte (l'ancienne est refusée aussitôt, ou après une période de transition de
30 jours au plus), le désactiver ou le réactiver :

```bash
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --renouveler-cle=<id du marchand> [--recouvrement=P7D]
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --desactiver-marchand=<id du marchand>
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --reactiver-marchand=<id du marchand>
```

Renouveler le secret de notification (pendant la transition, chaque notification porte les deux signatures) :

```bash
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --renouveler-secret=<id du marchand> [--recouvrement=P7D]
```

Changer l'URL de notification d'un compte (les notifications en attente suivent) :

```bash
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --changer-url-notification=<id du marchand> --url-notification=https://…
```

Le tableau de bord **Nexus Pay** est provisionné dans Grafana : paiements par minute, résultats de l'outbox, latence et taux d'échec des opérateurs, arriéré, webhooks en attente.

## API

> **Intégrateurs** : le guide complet (idempotence, suivi d'un paiement, erreurs, recommandations, tests en local) est dans [docs/INTEGRATION.md](docs/INTEGRATION.md).

### Créer un paiement

```bash
curl -X POST http://localhost:8080/api/v1/payments \
  -H "Authorization: Bearer $NEXUSPAY_API_KEY" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: 6f1c2a9e-cmd-1042" \
  -d '{"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "CMD-1042"}'
```

`201 Created` avec le paiement en `PENDING`. La même requête rejouée renvoie `200` et l'en-tête `Idempotent-Replayed: true`.

Le numéro doit appartenir au réseau de l'opérateur choisi : préfixes 70 à 73 et 90 à 93 pour `TMONEY` (Yas Togo), 78, 79 et 96 à 99 pour `FLOOZ` (Moov Africa Togo). Sinon : `400 VALIDATION_ERROR`, avec un message qui nomme le champ en faute.

L'opérateur est contacté **après** la réponse, en arrière-plan : `providerReference` vaut `null` dans la réponse `201`, puis est renseignée en général dans la seconde. Consulter le paiement (`GET`) pour la lire. Si l'opérateur reste injoignable après 5 tentatives, le paiement passe en `FAILED`.

### Consulter un paiement et son audit

```
GET /api/v1/payments/{id}           (avec l'en-tête Authorization)
GET /api/v1/payments/{id}/audit
GET /api/v1/payments?merchantReference=CMD-42   (recherche par référence de commande, au plus 100)
```

### Notification d'un opérateur (webhook)

```
POST /api/v1/webhooks/{tmoney|flooz}
X-NexusPay-Signature: <hex HMAC-SHA256 du corps avec le secret de l'opérateur>

{"providerReference": "TM-…", "status": "SUCCESS"}
```

`200` avec le paiement mis à jour. `202 Accepted` si la référence n'est pas encore connue (l'opérateur a notifié avant que Nexus Pay ait enregistré sa réponse) : la notification est conservée et appliquée automatiquement dès que la référence apparaît. Dans les deux cas, inutile de relancer.

## Architecture

```
api/          contrôleurs REST et gestion des erreurs
payment/      entité Payment, règles de transition, service
idempotency/  clés d'idempotence
provider/     adaptateurs opérateurs (simulateurs pour l'instant)
outbox/       appels opérateur hors transaction, reprise automatique
webhook/      vérification de signature et traitement des notifications
audit/        journal d'audit
```

Les opérateurs sont isolés derrière l'interface `PaymentProvider` : brancher la vraie API T-Money ou Flooz ne touche pas au reste du code.

## Feuille de route

- [x] Paiement idempotent, webhooks signés, audit, tests
- [x] Authentification des marchands (clé API + Spring Security)
- [x] Notifications au marchand (appel signé vers son URL, avec reprise automatique)
- [x] Pattern outbox : appel opérateur hors transaction, avec reprise automatique
- [x] Expiration des paiements restés `PENDING` (30 min, configurable) : `FAILED` avec `expiredAt`
- [x] Annulation d'un paiement `PENDING` et remboursement total ou partiel d'un paiement `SUCCESS` (appel opérateur au format provisoire, comme l'initiation)
- [~] Rapprochement quotidien avec les relevés des opérateurs : comparaison, écarts, exécution rejouable, commande `--rapprocher=AAAA-MM-JJ` et jauge Grafana prêts. Lecture des relevés à écrire quand leur format sera connu ; tâche quotidienne désactivée d'ici là
- [~] Clients HTTP T-Money / Flooz : client générique prêt (délais, annulation, classement des erreurs, clé d'idempotence), activable par `TMONEY_MODE=http` / `FLOOZ_MODE=http`. Format des messages à adapter à la documentation sandbox, pas encore disponible
- [x] Tests d'intégration PostgreSQL avec Testcontainers
- [x] Supervision : métriques Prometheus sur un port dédié (8081) et tableau de bord Grafana provisionné
