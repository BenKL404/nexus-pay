# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Projet

Nexus Pay : passerelle d'agrégation de paiements Mobile Money pour le Togo (T-Money, Flooz).
Spring Boot 3.5 / Java 21 / PostgreSQL 16 / Flyway. Voir [README.md](README.md) pour l'API et la feuille de route.

**La langue du projet est le français** : commentaires, Javadoc, noms de méthodes de test, messages d'erreur,
documentation et messages de commit sont rédigés en français. Les identifiants de code (classes, champs,
codes d'erreur) restent en anglais. Garder cette convention.

## Commandes

```bash
docker compose up -d                        # PostgreSQL + Prometheus (:9090) + Grafana (:3000), sur 127.0.0.1
NEXUSPAY_DB_PORT=5436 docker compose up -d  # si 5432 est pris : sur cette machine, 5432 à 5434 et 5440 le sont par d'autres projets
DB_URL=jdbc:postgresql://localhost:5436/nexuspay SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run   # API :8080, supervision :8081
SPRING_PROFILES_ACTIVE=dev java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --creer-marchand="Nom"   # crée un compte, affiche sa clé
./mvnw verify                               # compilation + tous les tests (~30 s, dont PostgreSQL via Docker)
./mvnw test -Dtest=PaymentApiTest           # une classe de test
./mvnw test -Dtest='PaymentApiTest#webhookRejoueEstIgnoreEtWebhookContradictoireRefuse'   # un seul test
```

**Toujours passer par `./mvnw`** : `mvn` n'est pas dans le `PATH` de cette machine. Le wrapper
(Maven 3.9.9, `distributionType=only-script`) télécharge Maven au premier appel. Pas de linter
configuré ; la CI ([.github/workflows/ci.yml](.github/workflows/ci.yml)) lance le même
`./mvnw -B verify` sur Temurin 21.

### JDK

Le projet cible Java 21 et **le JDK 21 doit être sélectionné explicitement** : le JDK par défaut du
système est un JDK 17 (`/usr/lib/jvm/java-17-openjdk-amd64`), qui ne peut pas compiler en `release 21`.
Un Temurin 21.0.13.1 LTS est installé dans le `$HOME` de l'utilisateur :

```bash
JAVA_HOME="$HOME/.jdks/jdk-21.0.13.1+2" ./mvnw -B verify
```

Si l'utilisateur a exporté `JAVA_HOME` dans son `~/.bashrc`, `./mvnw` suffit. Sinon le build échoue
avec `invalid target release: 21` — c'est un `JAVA_HOME` manquant, pas un problème de code, et la
réponse est de préfixer la commande comme ci-dessus, **jamais** d'abaisser `<java.version>` dans le
`pom.xml`. Les fonctionnalités de Java 21 (threads virtuels, `switch` à motifs sur types scellés,
record patterns) sont vérifiées comme disponibles sur ce JDK.

Attention en vérifiant une version de bytecode : Maven ne recompile pas si les sources n'ont pas changé,
donc `target/classes` peut dater d'un build précédent. Passer par `clean` (`major version: 65` = Java 21).

## Architecture

Découpage par domaine sous `src/main/java/tg/nexuspay/` : `api/` (REST + erreurs), `payment/`,
`idempotency/`, `provider/` (adaptateurs opérateurs), `outbox/`, `webhook/`, `audit/`, `common/`,
`merchant/` (comptes marchands), `security/` (authentification par clé d'API), `notification/`
(notifications aux marchands).

Trois flux, qui se rejoignent sur l'entité `Payment` :

1. **Création** — `PaymentController` → `PaymentService.create` : hache la requête, insère la clé
   d'idempotence, crée le `Payment` et une `OutboxTask`, écrit l'audit. Une seule transaction, **sans
   appel opérateur** : la réponse `201` a une `providerReference` nulle.
2. **Initiation** — `OutboxScheduling` (toutes les `poll-interval`) → `OutboxDispatcher.dispatchDue` :
   pour chaque tâche échue, en parallèle sur threads virtuels, réclame la tâche (transaction courte),
   appelle l'opérateur **hors transaction**, puis enregistre la référence ou programme une reprise
   (transaction courte). Abandon après `max-attempts` : le paiement passe en `FAILED`.
3. **Notification** — `WebhookController` → `WebhookService.handle` : vérifie la signature HMAC,
   retrouve le paiement par `providerReference`, applique le statut final, écrit l'audit. Référence
   encore inconnue : la notification est mise de côté dans `webhook_inbox` (`202 Accepted`), puis
   `WebhookService.reconcilierAnticipes`, appelé par la tâche de fond après le dispatcher, l'applique
   dès qu'un paiement porte la référence.

### Invariants à ne pas casser

**Idempotence.** Le mécanisme repose sur trois pièces qui doivent rester cohérentes :
`IdempotencyRecord` implémente `Persistable<IdempotencyRecord.Cle>` (clé composée **marchand + clé**,
migration `V5`) avec un flag `@Transient isNew` pour que Spring Data
fasse toujours un `INSERT` (et non un `merge`) ; `PaymentService.create` utilise `saveAndFlush` pour
provoquer la violation de clé primaire immédiatement ; `ApiExceptionHandler` traduit la
`DataIntegrityViolationException` qui en résulte en `409 CONCURRENT_REQUEST`.

Vérifié par [Exercice4ConcurrenceTest](src/test/java/tg/nexuspay/exercices/Exercice4ConcurrenceTest.java)
(20 requêtes simultanées, vrai serveur HTTP, espion `@MockitoSpyBean` sur le provider). Ne jamais
affaiblir son assertion `verify(tmoney, times(1))`. Historique utile : **avant** l'outbox, remplacer
`saveAndFlush` par `save` provoquait 10 appels opérateur avec des statuts HTTP corrects. **Depuis**
l'outbox, le même remplacement est sans effet sur le double débit (vérifié) : la création n'appelle plus
l'opérateur, et un perdant voit toute sa transaction annulée, tâche d'outbox comprise. `saveAndFlush`
reste préférable — les perdants échouent avant d'écrire la tâche et l'audit — mais ce n'est plus lui qui
protège le client.

**Outbox.** Les transitions d'une `OutboxTask` passent **uniquement** par les `UPDATE` conditionnels de
`OutboxTaskRepository` (`claim`, `complete`, `scheduleRetry`, `abandon`), qui renvoient 0 ou 1. Ne jamais
charger l'entité pour la modifier puis la sauvegarder : deux instances pourraient écrire chacune leur
état. `attempts` sert de jeton de clôture : un worker ne conclut que la tentative qu'il a réclamée. En
`IN_PROGRESS`, `next_attempt_at` est la fin du bail ; une tâche au bail expiré est reprise. Conséquences :

- garantie « au moins une fois » : l'opérateur peut recevoir deux fois la même demande (redémarrage en
  plein appel). `HttpPaymentProvider` envoie `payment.getId()` en en-tête `Idempotency-Key` ; tout
  nouvel adaptateur **doit** faire de même ;
- `lease` doit dépasser le `deadline` de chaque opérateur, sinon une seconde instance reprend une tâche
  encore en cours. **Vérifié au démarrage** par `OperatorsConfiguration.verifierDelais` ;
- un `ProviderException.Rejected` (refus définitif) fait abandonner la tâche dès la 1re tentative ;
  toute autre exception est réessayée ;
- `OutboxDispatcher` utilise `TransactionTemplate` et non `@Transactional` : l'appel opérateur doit
  rester hors transaction, et un `@Transactional` sur une méthode appelée via `this` serait ignoré
  (proxy contourné).

**Webhooks anticipés.** Un webhook signé peut arriver avant que sa référence soit enregistrée (refus
immédiat de l'opérateur, ou appel expiré chez nous mais traité chez lui). Il est mis de côté
(`WebhookInbox`, migration `V3`) et réconcilié par balayage périodique, pas au moment où le dispatcher
enregistre la référence : les deux transactions peuvent se croiser sans se voir, le balayage suivant voit
toujours les deux. Le `DELETE` conditionnel de `WebhookInbox.retirer` arbitre entre instances. Une
notification devenue contradictoire à la réconciliation est tracée (`WEBHOOK_CONFLICT`) et retirée, **sans
lever** — une exception annulerait le `DELETE` et la ferait revenir à chaque passage. Une notification
dont aucune référence n'apparaît est **archivée comme orpheline** après `nexuspay.webhook-inbox.orphan-after`
(1 h) par `WebhookOrphans` (étape de `OutboxScheduling.run` juste après la réconciliation) : déplacée dans
`webhook_orphans` (migration `V9`), audit `WEBHOOK_ORPHANED`, compteur, journal WARN. Même arbitrage par le
`DELETE` conditionnel ; la condition « aucun paiement » est une constante SQL partagée par la recherche et la
relecture. `webhook_orphans` n'a **pas** de contrainte d'unicité : un webhook renvoyé après archivage est
archivé une seconde fois (une violation invaliderait la transaction PostgreSQL). Le délai doit dépasser la
fenêtre de reprise de l'outbox (baux + délais de reprise, 3 min par défaut) : **vérifié au démarrage**. Une
référence qui apparaîtrait après l'archivage ne serait plus réconciliée : c'est au rapprochement (#7) de
l'attraper.

Piège PostgreSQL : une violation de contrainte **invalide toute la transaction** (H2 laisse continuer). Ne
jamais « insérer puis rattraper le doublon » dans une même transaction ; lire d'abord.

**Signature des webhooks.** Le corps est reçu en `byte[]` brut dans `WebhookController` parce que le HMAC
porte sur les octets exacts envoyés par l'opérateur. Ne pas remplacer ce paramètre par un DTO désérialisé :
Jackson normaliserait le JSON et la signature ne correspondrait plus. La comparaison passe par
`Hashing.constantTimeEquals`. La route est ouverte à tous et la signature ne se vérifie qu'une fois le corps en
mémoire : `WebhookController.lireCorps` le lit donc **borné** (`nexuspay.webhooks.max-body-size`, 16 Ko), refuse
un `Content-Length` trop grand sans rien lire et coupe un corps par morceaux au premier octet de trop (413
`PAYLOAD_TOO_LARGE`). Ne pas revenir à `@RequestBody byte[]`, qui lit tout. Vérifié par `WebhookTailleTest`
(vrai serveur : MockMvc annonce toujours la longueur et ne peut pas tester l'envoi par morceaux).

**Machine à états.** Les transitions de statut vivent dans l'entité (`Payment.complete`), pas dans le
service : `PENDING → SUCCESS/FAILED` uniquement, un statut final est définitif. `WebhookService` ajoute
la couche idempotente par-dessus (même statut rejoué = ignoré, statut contradictoire = 409).

**Audit transactionnel.** `AuditService.record` est annoté `Propagation.MANDATORY` : il *doit* être appelé
depuis une transaction existante, sinon il lève une exception. C'est volontaire — une trace ne doit jamais
survivre à une opération annulée.

**Mutations implicites.** Les entités chargées ou créées dans une transaction sont persistées par dirty
checking : `attachProviderReference` et `complete` ne sont pas suivis d'un `save` explicite (y compris
dans les `TransactionTemplate` de `OutboxDispatcher`).

### Expiration des paiements

`ExpirationService.expirerEchus` (étape de `OutboxScheduling.run` entre l'archivage des orphelins et les
notifications) fait passer en `FAILED` les paiements `PENDING` **déjà transmis** (`providerReference` non
nulle) créés depuis plus de `nexuspay.expiration.delay` (30 min). Pas de nouveau statut : `Payment.expire`
passe par `complete` et renseigne `expiredAt` (migration `V7`, exposé dans `PaymentResponse`). Un paiement
encore dans l'outbox n'expire jamais : il pourrait être envoyé au client après son expiration. Ce filtre
est écrit deux fois (requête `findExpirable` et relecture dans la transaction) : un sabotage doit retirer
les deux.

Un webhook et l'expiration peuvent modifier le même paiement en même temps : c'est le **verrou optimiste**
(`@Version` sur `Payment`) qui tranche. `ApiExceptionHandler` traduit `OptimisticLockingFailureException` en
`409 CONCURRENT_REQUEST` (sans cela : 500) ; l'opérateur réessaie et trouve un statut final.

**Validation tardive** (SUCCESS reçu pour un paiement expiré) : le paiement **reste `FAILED`** et
l'opérateur reçoit le 409 habituel, mais `LateSuccessRecorder` trace l'anomalie (audit
`LATE_SUCCESS_AFTER_EXPIRY` une seule fois par paiement, compteur `nexuspay_payments_late_success_total`,
journal ERROR) pour un remboursement manuel. Il ouvre sa propre transaction (`REQUIRES_NEW`) : la
transaction du webhook est annulée par l'exception du 409 et emporterait la trace. Appelé dans
`WebhookService.handle` **et** `reconcilier`.

Tests : [ExpirationTest](src/test/java/tg/nexuspay/ExpirationTest.java) (et sa variante PostgreSQL). Les deux
courses sont **forcées** par `CountDownLatch` (une transaction suspendue pendant que l'autre valide) : une
course libre ne prouvait rien, l'expirateur traitant d'abord les paiements plus anciens des autres tests.

### Annulation par le marchand

`POST /api/v1/payments/{id}/cancel` → `PaymentService.annuler` : un `PENDING` passe en `FAILED` par
`Payment.cancel` (comme `expire` : pas de nouveau statut, `cancelledAt` renseigné, migration `V13`), audit
`PAYMENT_CANCELLED`, métrique d'origine `annulation`, notification. Idempotente (déjà annulé : 200, rien
réécrit) ; autre statut final : 409 `INVALID_TRANSITION` ; 404 pour le paiement d'un autre marchand. Pas
d'`Idempotency-Key`.

**L'opérateur ne doit jamais être appelé pour un paiement annulé.** Trois gardes, chacune vérifiée par un
sabotage dans [AnnulationTest](src/test/java/tg/nexuspay/AnnulationTest.java) :
- `OutboxTaskRepository.annulerEnAttente` ferme la tâche `PENDING` dans la transaction d'annulation (pas une
  tâche `IN_PROGRESS` : son jeton appartient au worker) ;
- à la réclamation, `OutboxDispatcher.process` relit le paiement : déjà final → tâche abandonnée sans appel,
  `Outcome.Cancelled` ;
- `onFailure` d'un paiement annulé pendant l'appel : tâche abandonnée, **aucune reprise**, pas de second
  passage en `FAILED`. `onSuccess` garde la référence (pour reconnaître un SUCCESS tardif).

Aucun opérateur ne retire une demande déjà sur le téléphone du client : un SUCCESS après annulation passe par
`LateSuccessRecorder` (action `LATE_SUCCESS_AFTER_CANCELLATION`, même compteur), via
`Payment.termineSansOperateur()`. Course avec un webhook ou l'expiration : verrou optimiste, 409
`CONCURRENT_REQUEST`. Limite connue : si `onSuccess` perd cette course, la référence n'est pas enregistrée et un
SUCCESS tardif finira en webhook orphelin (archivé, à investiguer).

### Remboursements

Package `refund/`, migration `V14`. `POST /api/v1/payments/{id}/refunds` (`Idempotency-Key` obligatoire, corps
`{amount, reason?}`), `GET …/refunds` et `GET …/refunds/{refundId}` (`RefundController`). Entité `Refund` à cycle de
vie propre ; le paiement **reste `SUCCESS`**. Total ou partiel, plusieurs par paiement.

- **Plafond** : `RefundService.create` verrouille le paiement (`PaymentRepository.findLockedById`, `SELECT … FOR
  UPDATE`) **avant** de lire le montant engagé (`RefundRepository.montantEngage` : réussis + en cours ; un échec
  libère son montant). Sans verrou, dix demandes simultanées dépassent le montant (vérifié par sabotage, H2 et
  PostgreSQL).
- **Idempotence** : clé par marchand propre aux remboursements, contrainte `UNIQUE (merchant_id, idempotency_key)`
  sur `refunds`, recherche faite **après** le verrou. Empreinte : paiement + montant + motif.
- **Envoi** : `RefundDispatcher`, copie assumée d'`OutboxDispatcher` (réclamer / appeler hors transaction /
  conclure ; UPDATE conditionnels de `RefundRepository`, jeton `attempts`, bail), réglages `nexuspay.outbox.*`. Étape
  de `OutboxScheduling.run` juste après l'outbox. La ligne `refunds` porte elle-même l'état d'envoi : l'entité n'est
  **jamais** sauvegardée après sa création. `IN_PROGRESS` est montré `PENDING` par l'API.
- **Opérateur** : `PaymentProvider.refund(payment, refund)` ; `HttpPaymentProvider` envoie `POST {base-url}/refunds`
  avec `Idempotency-Key` = id du remboursement (format **provisoire**, comme l'initiation ; ni numéro du payeur ni
  motif dans le corps). Les simulateurs renvoient `TMR-…` / `FLR-…`.
- Le motif est un texte libre du marchand : jamais dans l'audit ni les journaux.
- Hors périmètre : un paiement `FAILED` débité quand même (`LATE_SUCCESS_*`) se rembourse à la main.

Tests : [RemboursementTest](src/test/java/tg/nexuspay/RemboursementTest.java) (et sa variante PostgreSQL),
`HttpRemboursementTest` (adaptateur HTTP contre `FauxOperateur`). Sabotages vérifiés : sans verrou, échec qui ne
libère pas son montant, refus traité comme temporaire, succès non notifié, clé d'idempotence = id du paiement.

### Rapprochement avec les relevés des opérateurs (issue #7, en préparation)

Package `reconciliation/`, migration `V12`. **Aucune source de relevés n'existe en production** : le format des
relevés T-Money et Flooz est inconnu (pas de sandbox). Brancher un opérateur = écrire un `@Component` qui
implémente `ReleveOperateur` (`code()`, `lignes(jour)`, levée de `ReleveIndisponible` si le relevé n'est pas
publié) ; `RelevesOperateurs` l'indexe et refuse deux sources pour le même opérateur. Puis activer
`nexuspay.reconciliation.scheduling-enabled` (faux par défaut, forcé à faux en mode commande).

- `Rapprocheur.comparer` : comparaison pure, testée seule (`RapprocheurTest`). Écarts : `ABSENT_CHEZ_NOUS`,
  `ABSENT_CHEZ_OPERATEUR`, `STATUT_DIFFERENT`, `MONTANT_DIFFERENT`, `DOUBLON_RELEVE`. **Passage de minuit** : nos
  paiements du jour J sont cherchés dans les relevés de J **et J+1** ; les lignes du relevé de J sont cherchées parmi
  tous nos paiements, toutes dates confondues. Jour civil de Lomé (UTC+0).
- `RapprochementService.rapprocher(operateur, jour)` : relevés lus **hors transaction** ; ligne
  `reconciliation_runs (provider, run_day)` créée dans une **transaction séparée** (violation de clé rattrapée : piège
  PostgreSQL) ; puis une transaction qui **verrouille** cette ligne (`SELECT … FOR UPDATE`), remplace les écarts du
  jour (`DELETE` + `INSERT`), met à jour la ligne et écrit l'audit `RECONCILIATION_RUN`. Rejouable, jamais d'écarts
  doublés entre exécutions simultanées. Relevé de J ou J+1 indisponible : statut `RELEVE_INDISPONIBLE`, **écarts
  précédents conservés**. Exception : `ECHEC`.
- **Aucune correction automatique** de statut : un écart s'examine à la main.
- `RapprochementScheduling` (cron `nexuspay.reconciliation.cron`, 4 h 30 à Lomé) rapproche J-2 pour chaque
  opérateur. Un jour manqué se rejoue par `--rapprocher=AAAA-MM-JJ [--operateur=TMONEY]` (`RapprochementCommand`,
  option listée dans `MerchantAdminCommand.COMMANDES`, que `MerchantAdminCommand` laisse passer).
- Jauge `nexuspay_reconciliation_discrepancies{type}` : écarts des 7 derniers jours (pas encore de suivi du
  traitement d'un écart). Colonne nommée `run_day` et non `day`, mot réservé de H2.

Tests : `RapprochementTest` (faux relevé T-Money programmable, importé par `@Import` pour que la sous-classe
PostgreSQL le voie ; Flooz sans source) et `RapprochementPostgresTest`. Sabotages vérifiés : sans `FOR UPDATE`,
sans `DELETE`, sans relevé de J+1, sans rattrapage de la violation de clé.

### Notifications aux marchands

Quand un paiement devient `SUCCESS` ou `FAILED`, `NotificationService.paiementTermine` écrit une
`MerchantNotification` (migration `V6`) **dans la même transaction** (`Propagation.MANDATORY`, comme l'audit).
Il est appelé aux **cinq** endroits où un paiement devient final : `WebhookService.handle`,
`WebhookService.reconcilier`, l'abandon dans `OutboxDispatcher.onFailure`, `ExpirationService` et
`PaymentService.annuler`. Un nouveau chemin vers un statut
final doit l'appeler aussi, juste après `PaymentMetrics.termine`. Rien n'est créé sans marchand ni URL.
Les remboursements ont leur pendant, `remboursementTermine` (`refund.succeeded` / `refund.failed`). L'unicité
porte sur `(subject_id, event_type)` (migration `V14`) : le sujet est le paiement ou le remboursement.

`NotificationDispatcher` (dernière étape de `OutboxScheduling.run`) suit **exactement** le modèle de
`OutboxDispatcher` : réclamer / envoyer hors transaction / conclure, `UPDATE` conditionnels, bail et jeton de
clôture, threads virtuels. Duplication assumée plutôt que généraliser l'outbox éprouvée. 8 tentatives sur
environ 21 min, puis `FAILED` ; le statut du paiement n'est jamais touché.

Contrat avec le marchand, à ne pas changer sans mettre à jour le guide : corps figé en base (mêmes octets à
chaque tentative) ; en-têtes `X-NexusPay-Event-Id` = `Idempotency-Key` = id de la notification, identique à
chaque tentative ; `X-NexusPay-Signature: v1=<hex HMAC-SHA256(secret, horodatage + "." + corps)>` avec
`X-NexusPay-Timestamp` en secondes Unix (pendant un renouvellement du secret : **deux** signatures,
`v1=<nouveau>,v1=<ancien>`, le marchand accepte si l'une correspond) ; **HTTP/1.1 imposé** (sans cela, le client Java envoie
`Upgrade: h2c` sur `http://`, constaté en capture) ; redirections non suivies ; délai global + `cancel(true)`.
`NotificationProperties` refuse au démarrage un `deadline` ≥ `lease` (contrôle dans le constructeur du record).
L'URL et le secret sont relus à chaque envoi : un changement d'URL ou de secret vaut aussi pour les notifications
en attente (vérifié par `NotificationTest`).

**Destinations (SSRF).** Une URL de notification vient de l'extérieur et la requête part de notre réseau :
`merchant/UrlNotificationPolicy` n'accepte que `https` vers des adresses **publiques** (refus : boucle locale,
`0.0.0.0`, réseaux privés, lien local dont les métadonnées cloud `169.254.169.254`, NAT des opérateurs
`100.64/10`, `fc00::/7`, IPv4 cachée dans une IPv6, multidiffusion et plages réservées). Deux contrôles :
**à l'enregistrement** (`MerchantService`, création et changement d'URL ; un hôte qui ne se résout pas encore
est accepté) et **avant chaque envoi** (`NotificationSender.envoyer`, sur toutes les adresses résolues, avant
toute connexion ; refus = tentative échouée). Les redirections non suivies empêchent le contournement par un
`3xx`. Limite assumée : le client HTTP résout l'hôte une seconde fois ; le cache DNS de la JVM (30 s) réduit
la fenêtre d'un DNS rebinding sans la fermer, le filtrage réseau sortant reste la vraie défense. Les messages de
refus ne recopient jamais l'URL (elle peut porter un jeton). `nexuspay.notifications.allow-insecure-urls=true`
lève tout cela (propriétés de test, profil `dev`) ; il n'est **pas** posé en mode commande, qui sert aussi à
enregistrer les marchands de production. Tests : `UrlNotificationPolicyTest`, `NotificationDestinationTest`.

**Renouvellement du secret** (`--renouveler-secret=<id> [--recouvrement=P7D]`, 30 jours au plus) : le secret
courant passe dans `previous_notification_secret` (migration `V11`) jusqu'à `previous_secret_expires_at` ;
`Merchant.secretsDeSignature` renvoie le nouveau puis l'ancien tant que la transition court (borne exclue), et
`NotificationSender.signatures` les joint par des virgules. Deux secrets au plus : un second renouvellement
remplace celui en transition. Sans transition, l'ancien ne signe plus rien ; le marchand refuse (401) et la
reprise automatique livre une fois son secret à jour. Les récepteurs du guide acceptent une **liste** de
signatures : ils ont été ré-exécutés tels quels contre l'application (transition avec l'ancien secret, puis le
nouveau, puis bascule sans transition).

Tests : [NotificationTest](src/test/java/tg/nexuspay/NotificationTest.java) (et sa variante PostgreSQL) crée un
marchand par test, pointant vers un `FauxOperateur` **statique fermé à l'arrêt de la JVM** — pas par un
`@AfterAll`, qui le fermait avant la sous-classe PostgreSQL.

### Authentification des marchands

`/api/v1/payments/**` exige `Authorization: Bearer np_…`. `ApiKeyAuthenticationFilter` hache la clé
(SHA-256) et cherche une clé **non expirée** de même empreinte, appartenant à un marchand **actif** ; le contrôleur reçoit le marchand par
`@AuthenticationPrincipal MerchantPrincipal`. `/api/v1/webhooks/**` reste ouvert : les opérateurs
s'authentifient par signature HMAC, pas par clé. Tout le reste (supervision sur 8081, `/error`) est ouvert
par une seconde chaîne de filtres.

Règles à respecter :

- **Jamais la clé en clair en base** : seulement `key_hash` (SHA-256 ; suffisant pour une clé
  aléatoire de 256 bits, bcrypt inutile) et `key_prefix` (11 caractères), dans `merchant_api_keys`
  (migration `V10`, qui a repris les anciennes colonnes de `merchants`). Le secret de notification,
  lui, est en clair : il servira à signer.
- **Le paiement d'un autre marchand répond 404**, identique à un paiement inexistant
  (`PaymentService.getForMerchant`). Jamais 403 : il révélerait l'existence du paiement. La recherche par
  référence (`GET /payments?merchantReference=`) filtre sur le marchand **dans la requête** (index `V8`) ;
  elle renvoie une liste, vide plutôt que 404, bornée à `PaymentService.RECHERCHE_MAX` (100).
- **Clé absente, invalide ou compte désactivé** : même `401 UNAUTHORIZED`, format RFC 9457, sans
  `;charset` dans le `Content-Type` (identique aux autres erreurs).
- `ApiKeyAuthenticationFilter` **n'est pas un `@Component`** : Spring Boot enregistrerait tout bean
  `Filter` comme filtre de servlet global, et il s'exécuterait deux fois.
- `UserDetailsServiceAutoConfiguration` est exclue dans `NexusPayApplication` : sinon Spring Security crée
  un utilisateur et écrit son mot de passe dans les journaux.
- Les paiements créés **avant** les comptes (`merchant_id` NULL) ne sont visibles par personne via l'API.

**Création d'un compte** : `java -jar …jar --creer-marchand="Nom" [--url-notification=https://…]`.
`NexusPayApplication.main` détecte l'option, démarre **sans serveur web ni tâche de fond**, et
`MerchantAdminCommand` affiche la clé et le secret sur la sortie standard (jamais dans les journaux), une
seule fois. **Changement d'URL** : `--changer-url-notification=<id> --url-notification=https://…` (même
validation qu'à la création, audit `MERCHANT_NOTIFICATION_URL_CHANGED` sans `payment_id` et réduit aux **hôtes** :
une URL peut porter un jeton). Toute nouvelle option de commande doit être ajoutée à
`MerchantAdminCommand.COMMANDES`, sinon `main` démarre le serveur web ; une seule commande par appel.

**Clé et état du compte** : un marchand peut avoir **plusieurs clés valides** (`merchant_api_keys`, `expires_at`
nul = sans limite ; une clé révoquée est une clé expirée, jamais supprimée). `--renouveler-cle=<id>
[--recouvrement=P7D]` crée une clé et fixe la fin des anciennes à maintenant + recouvrement (0 par défaut :
refusées dès la validation, car `ApiKeyAuthenticationFilter` interroge la base à chaque requête, aucun cache ;
30 jours au plus). La fin n'est fixée que par l'`UPDATE` conditionnel `expirerAuPlusTard`, qui **ne prolonge
jamais** une clé : un renouvellement immédiat coupe aussi une clé en recouvrement. Authentification : clé non
expirée (`expires_at > maintenant`, borne exclue) **et** marchand actif. La nouvelle clé n'est affichée que sur
la sortie standard, l'audit `MERCHANT_API_KEY_RENEWED` ne garde que les préfixes. `--desactiver-marchand=<id>` / `--reactiver-marchand=<id>` : audit seulement si l'état change. Un compte
désactivé reçoit `401` mais ses paiements en cours sont **toujours traités et notifiés** (aucun filtre sur
`active` hors authentification ; vérifié par `NotificationTest`). Tests de rotation : `RotationClesTest` (horloge
de test) et sa variante PostgreSQL.

**Tests** : les marchands de test A, B et C (désactivé) sont créés par la migration **de test**
`src/test/resources/db/migration/V5_1__marchands_de_test.sql` (absente du jar) ; leurs clés sont dans
`MarchandsDeTest`. Une classe MockMvc qui doit être authentifiée importe **explicitement**
`@Import(AuthentificationDeTest.class)`, qui ajoute la clé de A à toutes ses requêtes ; un en-tête
`Authorization` explicite la remplace. `AuthentificationTest` n'importe rien, pour tester les refus. Les
appels directs à `PaymentService.create` prennent `MarchandsDeTest.A`.

### Erreurs HTTP

Toutes les erreurs sortent au format RFC 9457 avec une propriété `code` stable.

Les erreurs métier sont une hiérarchie **scellée** :
[BusinessError](src/main/java/tg/nexuspay/common/BusinessError.java) est une `sealed interface` dont
chaque cas est un record imbriqué portant ses données typées. `BusinessException` ne fait que la
transporter (`new BusinessException(new BusinessError.InvalidAmount(amount))`) ; il n'y a plus de code en
`String` au point de levée.

Deux `switch` **sans `default`** consomment cette hiérarchie : `BusinessError.message()` (texte) et
`ApiExceptionHandler.business` (statut HTTP + code). Pour ajouter une erreur : ajouter le record, puis
suivre les erreurs de compilation `the switch expression does not cover all possible input values` —
javac les révèle une par une. Ne jamais ajouter de `default` pour faire taire le compilateur : c'est
précisément la garantie que ce design apporte. Ajouter aussi la ligne correspondante dans
`Exercice3ErreursTest.contratHttp()` ; un test compare cette table aux `getPermittedSubclasses()` et
échoue si elle est incomplète.

Les codes renvoyés (`INVALID_TRANSITION`, etc.) sont des chaînes figées dans le handler, volontairement
découplées des noms de records : renommer un record ne doit pas changer l'API des marchands.

`NotFoundException` et `InvalidSignatureException` restent des exceptions distinctes, hors de la
hiérarchie scellée.

**Corps illisible et paramètres de chemin.** `spring.jackson.deserialization.accept-float-as-int: false` :
sans ce réglage, Jackson tronquait `"amount": 5000.5` en 5000, créant un paiement d'un autre montant sans
erreur. `ApiExceptionHandler.unreadable` nomme le champ fautif quand Jackson le connaît (`provider doit valoir
TMONEY ou FLOOZ`, `amount doit être un nombre entier`), sans jamais recopier la valeur reçue.
`MethodArgumentTypeMismatchException` (identifiant non UUID dans l'URL) est traduite au format RFC 9457 ;
avant, Spring répondait dans son propre format, sans `code`.

**Erreurs de validation du corps.** Parce que `PaymentController.create` porte des contraintes sur un
paramètre simple (l'en-tête `Idempotency-Key`), Spring 6.1+ valide toute la méthode d'un bloc et lève
`HandlerMethodValidationException`, **pas** `MethodArgumentNotValidException` — même pour les erreurs du
corps `@Valid`. C'est donc `ApiExceptionHandler.invalidMethodArguments` qui produit les messages
(`payerPhone doit être au format +228XXXXXXXX`). Jusqu'au chantier 7, ce gestionnaire répondait
« Paramètre invalide. » pour toute erreur de corps ; le gestionnaire de `MethodArgumentNotValidException`
n'était jamais appelé. Un test d'erreur de validation doit vérifier `$.detail`, pas seulement le 400.

**Langue des messages de validation.** Les messages par défaut de Hibernate Validator suivent la langue de
la JVM : français sur la machine de dev, anglais sous `-Duser.language=en` (vérifié : « must not be
blank »), donc potentiellement sur la CI ou en production. Un test qui vérifie `$.detail` doit porter sur un
message **explicite** (`@NotBlank(message = "ne doit pas être vide")`, comme sur la recherche par référence),
jamais sur un message par défaut.

**Numéro et opérateur.** `@PhoneMatchesProvider` (contrainte de classe sur `CreatePaymentRequest`)
refuse un numéro hors du réseau de l'opérateur. Les préfixes vivent dans l'enum `ProviderCode` (source :
Wikipédia / Agence Ecofin, fournie par l'utilisateur le 2026-12-01). Le validateur ne signale que cette
faute : format et opérateur absent restent l'affaire de `@Pattern` et `@NotNull`. La règle est sûre
parce qu'il **n'y a pas de portabilité des numéros au Togo** (changer d'opérateur, c'est changer de
numéro ; précisé par l'utilisateur le 2026-12-01). Si cela changeait, retirer l'annotation du record
suffirait à désactiver la règle. Les données de
test doivent rester cohérentes : un numéro en 90 avec `TMONEY`, en 96 avec `FLOOZ`.

### Appels HTTP aux opérateurs

Chaque opérateur a un mode (`nexuspay.operators.<op>.mode`) : `mock` (défaut, `Mock*Provider`) ou `http`
(`HttpPaymentProvider`, créé par `OperatorsConfiguration`). Les deux beans portent des conditions
inverses ; `ProviderRegistry` refuse de démarrer si deux adaptateurs déclarent le même opérateur.

**Le format des messages HTTP est provisoire** (`POST {base-url}/payments` et `POST {base-url}/refunds`,
réponse `{"reference": ...}`) : il a été défini sans documentation opérateur, faute d'accès sandbox. Ne pas le
présenter comme l'API réelle de T-Money ou Flooz. À l'arrivée de la doc, seuls `corps()`, le corps construit
dans `refund()` et `reference()` de `HttpPaymentProvider` devraient changer : `appeler()` (délai, annulation,
classement des erreurs) est commun aux deux appels.

Ce qui, en revanche, est vérifié et ne doit pas être simplifié :

- **Un délai global.** `HttpRequest.timeout` coupe un *silence* mais ne borne pas la durée totale
  (mesuré : un corps envoyé goutte à goutte a tenu 4,1 s avec un timeout de 1 s). Le délai passe donc
  par `sendAsync(...).get(deadline)`, **suivi de `cancel(true)`** : sans annulation, l'échange continue
  en arrière-plan (mesuré : 40 octets reçus sur 40 contre 11 avec annulation). Ne pas remplacer par un
  `send()` bloquant. `HttpRequest.timeout` n'est volontairement pas utilisé : à valeur égale, il est
  redondant (tous les tests passent sans lui).
- **Classement des erreurs** (`ProviderException`, scellée) : 2xx sans référence lisible, 408, 429, 5xx,
  401, 403 et erreurs réseau → `Transient` (réessayer) ; autres 4xx et 3xx → `Rejected` (abandon). 401/403
  sont temporaires exprès : un problème d'identifiants ne doit pas faire échouer les paiements.
- **Pas de données personnelles dans les messages d'erreur** : jamais le corps de la réponse, que
  l'opérateur peut remplir avec le numéro du payeur. Ces messages vont dans les journaux, `outbox_tasks`
  et l'audit.
- `base-url` vide (cas de `${TMONEY_BASE_URL:}` sans variable) est refusée au démarrage.

Les tests utilisent [FauxOperateur](src/test/java/tg/nexuspay/exercices/FauxOperateur.java) : un serveur
`com.sun.net.httpserver` du JDK, sur port aléatoire, dont le comportement se programme par
`Idempotency-Key`.

### Ajouter un opérateur

1. Ajouter la valeur dans l'enum `ProviderCode`.
2. Créer un `@Component` qui implémente `PaymentProvider` (`initiate` **et** `refund`, chacun avec sa clé
   d'idempotence) — `ProviderRegistry` le découvre tout seul via l'injection de `List<PaymentProvider>` et
   l'indexe par `code()`.
3. Donner ses préfixes mobiles à la constante d'enum (le constructeur les exige).
4. Ajouter le secret dans `WebhookProperties.secretFor` (le `switch` est exhaustif sur l'enum : l'oubli est
   une erreur de compilation) et la clé correspondante dans `application.yml` + `src/test/resources/application.properties`.
5. Ajouter le champ dans `OperatorProperties` (son `switch` `of()` est aussi exhaustif), la condition
   `@ConditionalOnProperty` sur le simulateur, et une méthode `@Bean` dans `OperatorsConfiguration`.

Les implémentations actuelles (`MockTMoneyProvider`, `MockFloozProvider`) sont des simulateurs : elles
renvoient une référence sans appel réseau.

## Base de données et tests

Le schéma est défini **uniquement** par les migrations Flyway dans
[src/main/resources/db/migration/](src/main/resources/db/migration/) ; `ddl-auto: none` partout, y compris en
test. Toute évolution d'entité exige une nouvelle migration `V<n>__*.sql`.

Les tests exécutent ces mêmes migrations sur **H2 en mode PostgreSQL** : les migrations doivent rester
compatibles avec les deux moteurs (d'où `GENERATED BY DEFAULT AS IDENTITY` plutôt que `BIGSERIAL`).

**Tests sur PostgreSQL** ([src/test/java/tg/nexuspay/postgres/](src/test/java/tg/nexuspay/postgres/)) :
`PaymentApiTest`, `Exercice4ConcurrenceTest`, `Exercice5OutboxTest` et `WebhookAnticipeTest` sont rejoués
sur un PostgreSQL 16 Testcontainers par **héritage** (`class XxxPostgresTest extends Xxx`), d'où le
`public` de ces classes parentes. Le conteneur (`PostgresConteneur`) est partagé par toutes ces classes.
Chacune implémente `SurPostgres`, qui vérifie que la base est bien PostgreSQL 16 — sans ce garde-fou, un
`@ServiceConnection` ignoré laisserait H2 prendre le relais en silence. Pour qu'un nouveau test
sensible aux verrous ou aux contraintes soit aussi joué sur PostgreSQL, ajouter une sous-classe ici.

Le conteneur **n'est jamais arrêté avant la fin de la JVM** (`PostgresConteneur.ConteneurPartage.stop()` est
vide, Ryuk le supprime ensuite). Avant, la fermeture d'un contexte (`@DirtiesContext` de `NotificationTest`)
l'arrêtait et le suivant le redémarrait sur un autre port, alors qu'un contexte mis en cache, partagé par deux
classes de configuration identique (`AnnulationPostgresTest`, `WebhookAnticipePostgresTest`), visait encore
l'ancien : « Connection refused ». Ne pas « nettoyer » ce `stop()`.

Ces tests sont **ignorés** (pas en échec) sans Docker. Piège rencontré : Spring Boot 3.5.7 fournit
Testcontainers 1.21.3, refusé par Docker Engine 29 (« client version 1.32 is too old »). Tous les tests
PostgreSQL étaient alors ignorés et le build restait vert ; d'où `testcontainers.version` 1.21.4 dans le
`pom.xml`. Après un `./mvnw verify`, vérifier que le décompte affiche `Skipped: 0`.

`PaymentApiTest` est un `@SpringBootTest` sans rollback ni nettoyage : la base est partagée entre les
méthodes de test. Les tests doivent donc générer des clés d'idempotence uniques (`UUID.randomUUID()`) et
raisonner en *variation* de compteurs (`payments.count()` avant/après) plutôt qu'en valeurs absolues.

**Configuration de test.** [src/test/resources/application.properties](src/test/resources/application.properties)
ne contient que des **surcharges** (base H2, secrets de test, tâche de fond désactivée), appliquées
par-dessus `src/main/resources/application.yml`, qui est donc chargé et vérifié par tous les tests. Ne
**jamais** renommer ce fichier en `application.yml` : sur le classpath des tests, il masquerait entièrement
celui de production (Spring ne charge que le premier `application.yml` trouvé). C'était le cas jusqu'au
chantier 8 : aucun test ne chargeait la configuration de production. `Exercice8MetriquesTest` vérifie
désormais qu'elle l'est.

La base H2 (`jdbc:h2:mem:nexuspay`, `DB_CLOSE_DELAY=-1`) est même partagée **entre classes de test**, y
compris celles qui ont leur propre contexte Spring. Conséquences pour l'outbox :

- la tâche de fond est désactivée en test (`nexuspay.outbox.scheduling-enabled=false`) ; un test qui a
  besoin d'une `providerReference` appelle `OutboxDispatcher.dispatchDue()` **en boucle jusqu'à liste
  vide** — un passage ne traite que `batch-size` tâches et peut tomber sur celles d'autres tests ;
- le dispatcher traite toutes les tâches échues : filtrer résultats et `verify` d'espion sur l'id ou la
  référence du paiement du test (`argThat(...)`), jamais `any()` ;
- [Exercice5PlanificationTest](src/test/java/tg/nexuspay/exercices/Exercice5PlanificationTest.java), seul
  test qui active la tâche de fond, porte `@DirtiesContext` : sans cela, son planificateur resterait
  actif dans le cache de contextes et traiterait les tâches des tests suivants ;
- [Exercice5OutboxTest](src/test/java/tg/nexuspay/exercices/Exercice5OutboxTest.java) remplace le bean
  `Clock` par une `TestClock` statique (`@TestBean`) pour tester backoff et bail sans attendre.

## Documentation des intégrateurs

[docs/INTEGRATION.md](docs/INTEGRATION.md) décrit le contrat de l'API pour les développeurs des marchands. Il
fait partie du contrat : **tout changement de point d'entrée, de champ, de code d'erreur, de statut HTTP ou
de comportement observable doit le mettre à jour dans la même pull request.** Ses exemples de réponse ont
été produits par l'API réelle ; en ajouter un, c'est le capturer sur l'application lancée, pas l'écrire de
mémoire. Il documente aussi honnêtement les limites actuelles (clé
renouvelable seulement sur demande, URL de notification non modifiable par l'API) : les retirer du guide quand elles
sont levées. Les récepteurs de notifications Python et Node.js du guide ont été exécutés tels quels contre
l'application ; en cas de changement du format de signature, les ré-éprouver de la même façon.

## Parcours d'apprentissage

[EXERCICES.md](EXERCICES.md) décrit un parcours Java avancé adossé aux manques réels du code et à la
feuille de route. Les énoncés vivent dans `src/test/java/tg/nexuspay/exercices/` sous l'extension
`.java.todo`, qui les exclut de la compilation jusqu'à ce que l'utilisateur les renomme en `.java`.

**L'utilisateur fait ces exercices lui-même**, sauf demande explicite de sa part. Ne pas
implémenter à sa place le code qu'un exercice en cours demande, ni modifier les assertions des tests
d'exercice pour les faire passer : le rôle attendu est de relire, expliquer et questionner.

Le chantier 1 (horloge injectable) a été **implémenté par Claude** le 2026-12-01 sur demande
explicite de l'utilisateur. Conséquence structurelle à connaître : aucune méthode de domaine
n'appelle `Instant.now()`, toutes reçoivent une `Clock` en paramètre, fournie par le bean de
[TimeConfiguration](src/main/java/tg/nexuspay/common/TimeConfiguration.java) (`Clock.systemUTC()` **tronquée à la
microseconde**, précision de la base : sans cela, la réponse à une écriture et une relecture donnaient deux
textes différents pour la même date ; vérifié par `PrecisionDatesTest` et sa variante PostgreSQL).
Tout nouveau code horodatant doit suivre cette règle.

Le chantier 2 (identité des entités) a été implémenté par Claude le 2026-12-01, également sur
demande. `Payment` et `IdempotencyRecord` ont un `equals`/`hashCode` fondé **uniquement** sur leur clé
attribuée à la construction, écrit avec `instanceof` et des getters (jamais `getClass()` ni l'accès
direct au champ de l'autre objet, à cause des proxies Hibernate). `AuditEvent`, dont l'id est
`@GeneratedValue`, n'en a **volontairement** pas : ne pas lui en ajouter sans relire sa Javadoc.

Le chantier 3 (erreurs typées) a été implémenté par Claude le 2026-12-01 sur demande ; voir la section
« Erreurs HTTP » ci-dessus.

Le chantier 4 (concurrence) a été implémenté par Claude le 2026-12-01 sur demande. Il n'a modifié aucun
code de production : il prouve l'idempotence existante (voir « Invariants ») et rend `TestClock` sûre
entre threads via `AtomicReference.updateAndGet`. Un champ `volatile` seul **ne suffit pas** (vérifié :
secondes perdues sous 10 000 threads) ; ne pas « simplifier » dans ce sens.

Le chantier 5 (outbox) a été implémenté par Claude le 2026-12-01 sur demande. Il **change le contrat de
l'API** : `POST /api/v1/payments` renvoie désormais `providerReference: null`, renseignée ensuite par le
dispatcher. Voir « Outbox » dans les invariants. Migration `V2__outbox.sql`.

Le chantier 6 (client HTTP) a été implémenté par Claude le 2026-12-01 sur demande. Les opérateurs restent
en mode `mock` par défaut ; voir « Appels HTTP aux opérateurs ».

Le chantier 7 (données personnelles) a été implémenté par Claude le 2026-12-01 sur demande ; voir
« Données personnelles ». Puis, une fois les préfixes opérateurs fournis par l'utilisateur, la
contrainte `@PhoneMatchesProvider` (voir « Erreurs HTTP »), qui a révélé et fait corriger le bug des
messages « Paramètre invalide. ». `ServiceLoader`, prévu au plan, n'a **pas** été utilisé faute de
besoin réel.

Le chantier 8 (mesure) a été implémenté par Claude le 2026-12-01 sur demande ; voir « Supervision et
mesures ». Il a aussi corrigé le masquage de la configuration de production en test.

**Méthode de vérification utilisée sur tous les chantiers** : saboter le mécanisme protégé et constater
qu'un test échoue. Piège rencontré : un sabotage qui **ne compile pas** ne fait échouer aucun test et
ressemble à un sabotage non détecté. Toujours afficher les erreurs de compilation lors d'un sabotage.

## Données personnelles

Le numéro du payeur ne doit jamais apparaître en clair dans un journal. Deux protections :

- les messages d'erreur des appels opérateur ne recopient pas le corps de la réponse (voir « Appels HTTP
  aux opérateurs ») ;
- dans un **record**, un composant sensible porte [`@Pii`](src/main/java/tg/nexuspay/common/Pii.java) et le
  record redéfinit `toString()` en `return PiiMasking.toString(this);` — le `toString()` généré par Java
  ignore les annotations et afficherait la valeur. `PiiMasking` lit `@Pii` par réflexion (cache par classe
  via `ClassValue`) et ne garde que les 2 derniers caractères.

[Exercice7PiiTest](src/test/java/tg/nexuspay/exercices/Exercice7PiiTest.java) parcourt tous les records de
production : un composant dont le nom contient `phone`, `telephone`, `msisdn` ou `email` sans `@Pii` fait
échouer le build, de même qu'un record `@Pii` dont le `toString()` affiche la valeur (vérifié en
construisant le record par réflexion). Limite : seuls les **records** sont couverts. L'entité `Payment` a un
champ `payerPhone` mais garde le `toString()` d'`Object`, qui n'affiche aucun champ ; lui en ajouter un
exigerait de masquer ce champ à la main.

## Supervision et mesures

**Métriques** sur `/actuator/prometheus`, servi sur le **port de supervision** (`management.server.port`,
8081, variable `MANAGEMENT_PORT`) et non sur celui de l'API : sur 8080, `/actuator` répond 404. Ce port ne
doit être ouvert qu'au réseau interne. Vérifié par `Exercice8MetriquesTest`, qui ne fixe pas lui-même le
port (sinon il passerait même si la configuration de production perdait la séparation).

| Métrique publiée | Type | Étiquettes | Où |
|---|---|---|---|
| `nexuspay_payments_total` | compteur | `provider` | `PaymentController`, après commit, rejeux exclus |
| `nexuspay_outbox_outcomes_total` | compteur | `outcome` | `OutboxDispatcher.etiquette` (switch exhaustif) |
| `nexuspay_provider_calls_seconds` | timer | `provider`, `result` | autour de l'appel opérateur |
| `nexuspay_outbox_backlog` | jauge | — | `OutboxMetrics` |
| `nexuspay_outbox_oldest_age_seconds` | jauge | — | `OutboxMetrics` ; le meilleur signal d'alerte |
| `nexuspay_payments_amount_xof` | histogramme | `provider` | `PaymentMetrics.cree` : volume, montant moyen et médian |
| `nexuspay_payments_completed_total` | compteur | `provider`, `status`, `origin` | `PaymentMetrics.termine`, **après commit** (`afterCommit`) |
| `nexuspay_payments_awaiting_customer` | jauge | `provider` | `PaymentMetrics` ; transmis, en attente de validation du client (index `V4`) |
| `nexuspay_webhook_inbox` | jauge | — | `WebhookInboxMetrics` ; webhooks en attente de leur référence |
| `nexuspay_webhook_inbox_oldest_age_seconds` | jauge | — | `WebhookInboxMetrics` ; référence jamais apparue si elle grandit |
| `nexuspay_webhook_orphans_total` | compteur | `provider` | `WebhookOrphans` ; webhook archivé sans paiement : **à investiguer** |
| `nexuspay_payments_late_success_total` | compteur | `provider` | `LateSuccessRecorder` ; validé après expiration : **remboursement manuel**, doit rester à 0 |
| `nexuspay_refunds_completed_total` | compteur | `provider`, `status` | `RefundDispatcher`, **après commit** ; remboursements terminés |
| `nexuspay_refund_outcomes_total` | compteur | `outcome` | `RefundDispatcher` ; résultats des tentatives d'envoi |
| `nexuspay_reconciliation_discrepancies` | jauge | `type` | `RapprochementMetrics` ; écarts de rapprochement des 7 derniers jours, à examiner |

**Grafana** : `docker compose up -d` démarre Prometheus (qui lit `host.docker.internal:8081`) et Grafana
(`http://localhost:3000`, consultation sans compte, admin/admin). Le tableau de bord est **provisionné**
depuis [supervision/grafana/dashboards/nexus-pay.json](supervision/grafana/dashboards/nexus-pay.json) :
modifier ce fichier, pas l'interface (`allowUiUpdates: false`). Il exploite aussi les métriques fournies
d'office par Spring Boot (requêtes HTTP, pool Hikari, JVM, journaux, tâche de fond). Chaque série doit avoir
un `legendFormat` : sans lui, les règles de couleur et de nom (`byName`) ne s'appliquent pas. Les panneaux de débit utilisent `rate()` :
des compteurs déjà remplis au premier relevé de Prometheus y apparaissent à 0, c'est normal.

Histogrammes publiés pour `nexuspay.provider.calls`, `nexuspay.payments.amount` et `http.server.requests`
(percentiles dans Grafana) : le garde-fou de confidentialité ignore leurs étiquettes `le` / `quantile`,
dont les valeurs (« 0.01258291 ») ressembleraient sinon à des numéros.

Règles : jamais d'identifiant ni de numéro en étiquette (cardinalité et confidentialité, vérifié par
`Exercice8MetriquesTest`) ; compter **après** le commit ; une jauge renvoie `NaN` au lieu de lever. Piège :
ne pas terminer un nom de compteur par `created` — Prometheus réserve `_created` et Micrometer le retire
(`nexuspay.payments.created` était publié `nexuspay_payments_total`). En test, `@AutoConfigureObservability`
est nécessaire pour que `/actuator/prometheus` existe.

**Épinglage des threads virtuels** — mesuré, aucun. Avec H2 : 100 threads virtuels démarrés pendant
`Exercice4ConcurrenceTest`, `Exercice5OutboxTest` et `Exercice6IntegrationTest`, 0 événement
`jdk.VirtualThreadPinned` au seuil de 0 ms. Avec le pilote PostgreSQL (`OutboxPostgresTest`,
`ConcurrencePostgresTest`) : 93 threads virtuels, 0 épinglage. Un témoin épinglé 1 ms est bien détecté.
Pour refaire la mesure :

```bash
./mvnw test -Dtest='Exercice5OutboxTest,Exercice4ConcurrenceTest,Exercice6IntegrationTest' \
  -DargLine="-XX:StartFlightRecording=filename=/tmp/pin.jfr,settings=profile,jdk.VirtualThreadPinned#threshold=0ms,jdk.VirtualThreadStart#enabled=true"
$JAVA_HOME/bin/jfr summary /tmp/pin.jfr | grep VirtualThread
```

Ne **pas** se fier à `-Djdk.tracePinnedThreads` sous Surefire : sa sortie est perdue (vérifié avec un
témoin volontairement épinglé, qui n'a rien affiché).

**Micro-benchmarks JMH** dans `src/test/java/tg/nexuspay/bench`, hors de `./mvnw verify` (le nom de classe
ne finit pas par `Test`) :

```bash
./mvnw -q test-compile dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile=/tmp/cp.txt
$JAVA_HOME/bin/java -cp "target/test-classes:target/classes:$(cat /tmp/cp.txt)" org.openjdk.jmh.Main HashingBenchmark
```

## Montants

Les montants sont des `long` en francs CFA (XOF), devise sans centimes. Ne jamais introduire de
`BigDecimal` ni de division sur un montant.

## Secrets

Les secrets de webhook ont des valeurs par défaut de développement dans `application.yml`
(`dev-tmoney-secret`, etc.) surchargées par les variables d'environnement `TMONEY_WEBHOOK_SECRET` /
`FLOOZ_WEBHOOK_SECRET`. Ne pas committer de vrai secret dans ce fichier.

Ces valeurs étant publiques, quiconque les connaît forge un webhook `SUCCESS` (constaté sur l'application lancée
avant correction). Le constructeur de `WebhookProperties` **refuse donc de démarrer** avec un secret absent, de
développement ou de moins de 32 caractères, sauf `nexuspay.webhooks.allow-dev-secrets=true`
: posé dans les propriétés de test, dans les propriétés par défaut du mode commande (pas de serveur web, aucun
webhook reçu) et dans le profil `dev` ([application-dev.yml](src/main/resources/application-dev.yml)), qui sert au
développement local. Un
secret absent est refusé même avec le drapeau. Les messages nomment la variable, jamais la valeur. Tests :
`WebhookPropertiesTest`.

**Mot de passe de la base.** Pas de valeur par défaut dans `application.yml` (`${DB_PASSWORD:}`) : celui de
`docker-compose.yml`, `nexuspay`, public, n'est fourni que par le profil `dev`. `common/MotDePasseBaseVerification`,
un `EnvironmentPostProcessor` enregistré dans `META-INF/spring.factories`, refuse de démarrer avec ce mot de passe
hors profil `dev` (`nexuspay.database.allow-dev-password`), mode commande compris. C'est un contrôle sur
l'environnement et non un bean : un bean pouvait être créé après Flyway, qui aurait déjà migré la base. Il doit
passer **après** le chargement des fichiers (`LOWEST_PRECEDENCE`), sinon `DB_PASSWORD=nexuspay` lu à travers
`application.yml` passe inaperçu. Mot de passe vide accepté (authentification par certificat possible). Tests :
`MotDePasseBaseVerificationTest`, par de vrais démarrages d'une application vide ; celui de `DB_PASSWORD` ne
charge que `application.yml`, l'`application.properties` des tests fixant un mot de passe vide.
