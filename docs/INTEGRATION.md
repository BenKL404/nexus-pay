# Guide d'intégration — API Nexus Pay v1

Ce guide s'adresse aux développeurs qui intègrent les paiements Mobile Money (T-Money, Flooz) dans un site ou une application marchande.

Tous les exemples de réponse de ce document ont été produits par l'API réelle ; seuls les identifiants et les dates changent d'un appel à l'autre.

---

## Sommaire

1. [En bref](#1-en-bref)
2. [À lire avant de commencer : ce que l'API ne fait pas encore](#2-à-lire-avant-de-commencer--ce-que-lapi-ne-fait-pas-encore)
3. [Notions](#3-notions)
4. [S'authentifier](#4-sauthentifier)
5. [Créer un paiement](#5-créer-un-paiement)
6. [Rejouer une requête sans risque : l'idempotence](#6-rejouer-une-requête-sans-risque--lidempotence)
7. [Suivre un paiement](#7-suivre-un-paiement)
8. [Consulter l'historique d'un paiement](#8-consulter-lhistorique-dun-paiement)
9. [Erreurs](#9-erreurs)
10. [Recommandations d'intégration](#10-recommandations-dintégration)
11. [Liste de contrôle avant la mise en production](#11-liste-de-contrôle-avant-la-mise-en-production)
12. [Tester en local](#12-tester-en-local)

---

## 1. En bref

```
 Votre serveur                Nexus Pay                          Opérateur              Client
      │                           │                                  │                     │
      │ POST /payments ──────────▶│ enregistre le paiement           │                     │
      │◀──── 201  PENDING ────────│                                  │                     │
      │      providerReference=null                                  │                     │
      │                           │ ── demande de paiement ─────────▶│                     │
      │                           │    (en arrière-plan, ~1 s)       │ ── demande ────────▶│
      │                           │                                  │   sur le téléphone  │
      │ GET /payments/{id} ──────▶│                                  │                     │
      │◀──── PENDING, providerReference renseignée                   │                     │
      │                           │                                  │◀── valide ou refuse │
      │                           │◀──────── notification ───────────│                     │
      │ GET /payments/{id} ──────▶│                                  │                     │
      │◀──── SUCCESS ou FAILED ───│                                  │                     │
```

1. Vous **créez** le paiement avec le montant, l'opérateur et le numéro du client.
2. Nexus Pay transmet la demande à l'opérateur, en arrière-plan.
3. Le client reçoit une demande de validation sur son téléphone et la valide (ou la refuse).
4. Vous **consultez** le paiement jusqu'à ce qu'il soit `SUCCESS` ou `FAILED`.

| | |
|---|---|
| URL de base (environnement local) | `http://localhost:8080` |
| URL de base (production) | pas encore définie |
| Authentification | clé d'API, en-tête `Authorization: Bearer …` ([§ 4](#4-sauthentifier)) |
| Format | JSON, encodage UTF-8 |
| Devise | franc CFA (`XOF`) uniquement |
| Opérateurs | T-Money (`TMONEY`), Flooz (`FLOOZ`) |

---

## 2. À lire avant de commencer : ce que l'API ne fait pas encore

Ces limites conditionnent la façon d'intégrer. Elles sont prévues dans la feuille de route du projet, mais **aucune n'est disponible aujourd'hui**.

| Limite | Conséquence pour vous |
|---|---|
| **Nexus Pay ne vous notifie pas** | Il n'existe pas d'appel de retour (callback) vers le marchand. Vous devez **interroger** le paiement pour connaître son issue ([§ 7](#7-suivre-un-paiement)). |
| **Un paiement `PENDING` n'expire jamais** | Si le client ne valide pas la demande sur son téléphone, le paiement reste `PENDING` indéfiniment. C'est à vous de décider au bout de combien de temps vous cessez d'attendre ([§ 10](#10-recommandations-dintégration)). |
| **Pas d'annulation ni de remboursement** | Un paiement créé ne peut pas être annulé par l'API. |
| **Pas de renouvellement de clé d'API** | Une clé ne peut pas être remplacée par l'API. En cas de perte ou de fuite, contactez l'équipe Nexus Pay, qui peut désactiver votre compte ([§ 4](#4-sauthentifier)). |
| **Pas de recherche** | On ne peut retrouver un paiement que par l'identifiant `id` renvoyé à sa création, pas par votre référence de commande. Conservez cet `id`. |

---

## 3. Notions

### Montants

Les montants sont des **nombres entiers de francs CFA**, sans centimes : `5000` signifie 5 000 F CFA.

Un nombre décimal est **refusé**, même `5000.0`, pour qu'aucun montant ne soit jamais arrondi à votre insu.

### Opérateurs et numéros

Un porte-monnaie Mobile Money est lié à la carte SIM du client : le numéro doit appartenir au réseau de l'opérateur choisi.

| `provider` | Porte-monnaie | Réseau | Préfixes acceptés (après `+228`) |
|---|---|---|---|
| `TMONEY` | T-Money | Yas Togo (ex-Togocom) | 70, 71, 72, 73, 90, 91, 92, 93 |
| `FLOOZ` | Flooz | Moov Africa Togo | 78, 79, 96, 97, 98, 99 |

Le numéro s'écrit au format international, **sans espace** : `+228` suivi de 8 chiffres, par exemple `+22890123456`.

Proposez à votre client de choisir son opérateur, ou déduisez-le du préfixe de son numéro avec le tableau ci-dessus.

### Statuts

| `status` | Signification | Peut encore changer ? |
|---|---|---|
| `PENDING` | Paiement en cours : pas encore transmis à l'opérateur, ou en attente de la validation du client | Oui |
| `SUCCESS` | Le client a validé, le paiement est réussi | **Non, définitif** |
| `FAILED` | Le client a refusé, l'opérateur a refusé, ou l'opérateur est resté injoignable | **Non, définitif** |

Un paiement passe toujours de `PENDING` à `SUCCESS` ou à `FAILED`, une seule fois. Un statut final ne change plus jamais.

### Dates

Les dates sont au format ISO 8601, en UTC (suffixe `Z`) : `2026-12-02T09:38:25.932327Z`.

La précision des fractions de seconde varie d'une réponse à l'autre (9 chiffres juste après la création, 6 ensuite). Comparez les dates en les lisant comme des dates, jamais comme du texte.

---

## 4. S'authentifier

Chaque appel à `/api/v1/payments` doit porter la **clé d'API** de votre compte, dans l'en-tête `Authorization` :

```
Authorization: Bearer np_…
```

### Obtenir une clé

L'équipe Nexus Pay crée votre compte et vous transmet, par un canal sûr :

| | |
|---|---|
| **Clé d'API** | `np_` suivie de 43 caractères. Elle identifie votre compte à chaque appel. |
| **Secret de notification** | `whsec_` suivi de 43 caractères. Il servira à vérifier les notifications que Nexus Pay vous enverra (fonctionnalité à venir). Conservez-le dès maintenant. |

Ces deux valeurs ne vous sont communiquées **qu'une seule fois**. Nexus Pay ne conserve qu'une empreinte de votre clé, pas la clé elle-même : personne ne pourra vous la renvoyer.

### Protéger la clé

- **Utilisez-la uniquement depuis votre serveur.** Placée dans une page web ou une application mobile, n'importe qui pourrait l'extraire.
- **Rangez-la dans un gestionnaire de secrets ou une variable d'environnement**, jamais dans le code source ni dans un dépôt Git.
- **En cas de fuite, prévenez immédiatement l'équipe Nexus Pay** : la clé donne accès à tous les paiements de votre compte. Il n'existe pas encore de renouvellement de clé ; l'équipe peut désactiver le compte.

### Exemple

```bash
curl http://localhost:8080/api/v1/payments/08948bc7-335e-42e0-b0c1-b4de2e5174a1 \
  -H "Authorization: Bearer $NEXUSPAY_API_KEY"
```

### Clé absente ou invalide : `401`

```
HTTP/1.1 401
WWW-Authenticate: Bearer
Content-Type: application/problem+json
```

```json
{
  "type": "about:blank",
  "title": "Unauthorized",
  "status": 401,
  "detail": "Clé d'API absente ou invalide. En-tête attendu : Authorization: Bearer <clé>.",
  "instance": "/api/v1/payments",
  "code": "UNAUTHORIZED"
}
```

La réponse est la même que la clé soit absente, mal écrite, inconnue ou celle d'un compte désactivé : volontairement, elle ne dit pas laquelle.

### Ce que voit votre compte

- **Uniquement vos paiements.** Le paiement d'un autre marchand répond `404`, exactement comme un paiement inexistant.
- **Vos clés d'idempotence sont propres à votre compte.** Un autre marchand peut utiliser la même valeur (`cmd-1`…) sans aucun effet sur vos paiements.

---

## 5. Créer un paiement

```
POST /api/v1/payments
```

### En-têtes

| En-tête | Obligatoire | Description |
|---|---|---|
| `Authorization` | **oui** | `Bearer` suivi de votre clé d'API ([§ 4](#4-sauthentifier)) |
| `Content-Type` | oui | `application/json` |
| `Idempotency-Key` | **oui** | Identifiant unique de **votre tentative de paiement**, 100 caractères au plus. Voir [§ 6](#6-rejouer-une-requête-sans-risque--lidempotence). |

### Corps

| Champ | Type | Obligatoire | Règles |
|---|---|---|---|
| `amount` | entier | oui | Strictement positif, en F CFA, sans décimale |
| `provider` | texte | oui | `TMONEY` ou `FLOOZ` |
| `payerPhone` | texte | oui | `+228` suivi de 8 chiffres, préfixe du réseau de l'opérateur ([§ 3](#opérateurs-et-numéros)) |
| `merchantReference` | texte | oui | Votre référence (numéro de commande…), 64 caractères au plus. Nexus Pay ne vérifie pas son unicité. |

### Exemple

```bash
curl -X POST http://localhost:8080/api/v1/payments \
  -H "Authorization: Bearer $NEXUSPAY_API_KEY" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: cmd-1042-essai-1" \
  -d '{"amount": 5000, "provider": "TMONEY", "payerPhone": "+22890123456", "merchantReference": "CMD-1042"}'
```

### Réponse : `201 Created`

```
HTTP/1.1 201
Location: /api/v1/payments/a51ba466-6423-460f-b1cd-d1b39bdda3a1
Content-Type: application/json
```

```json
{
  "id": "a51ba466-6423-460f-b1cd-d1b39bdda3a1",
  "amount": 5000,
  "currency": "XOF",
  "provider": "TMONEY",
  "merchantReference": "CMD-1042",
  "providerReference": null,
  "status": "PENDING",
  "createdAt": "2026-12-02T09:38:25.932327124Z",
  "updatedAt": "2026-12-02T09:38:25.932327124Z"
}
```

| Champ | Description |
|---|---|
| `id` | Identifiant Nexus Pay du paiement. **À conserver** : c'est le seul moyen de le retrouver. |
| `amount`, `currency` | Montant et devise (toujours `XOF`). |
| `provider` | Opérateur choisi. |
| `merchantReference` | Votre référence, telle que vous l'avez envoyée. |
| `providerReference` | Référence de la transaction chez l'opérateur. **`null` à la création** : l'opérateur est contacté juste après la réponse. Renseignée en général dans la seconde. |
| `status` | Toujours `PENDING` à la création. |
| `createdAt`, `updatedAt` | Date de création et de dernière modification. |

Un `201` signifie que le paiement est **enregistré**, pas qu'il est réussi : le client n'a encore rien validé.

---

## 6. Rejouer une requête sans risque : l'idempotence

Un réseau peut couper au mauvais moment : votre requête est arrivée, le paiement a été créé, mais la réponse s'est perdue. Si vous réessayez avec une **nouvelle** requête, vous risquez de créer un second paiement et de débiter le client deux fois.

L'en-tête `Idempotency-Key` l'empêche :

| Situation | Réponse |
|---|---|
| Clé jamais vue | `201 Created`, paiement créé |
| **Même clé, même corps** | `200 OK` avec l'en-tête `Idempotent-Replayed: true` et **le même paiement** (même `id`) : rien n'est recréé |
| Même clé, corps différent | `422`, code `IDEMPOTENCY_KEY_REUSED` |
| Même clé, deux requêtes au même instant | La première crée le paiement ; les autres reçoivent `409`, code `CONCURRENT_REQUEST` |

Rejeu de la même requête :

```
HTTP/1.1 200
Idempotent-Replayed: true
```

```json
{
  "id": "a51ba466-6423-460f-b1cd-d1b39bdda3a1",
  "amount": 5000,
  "status": "PENDING",
  "...": "…"
}
```

Même clé, montant différent :

```json
{
  "type": "about:blank",
  "title": "Unprocessable Entity",
  "status": 422,
  "detail": "Cette clé d'idempotence a déjà été utilisée pour une autre requête.",
  "instance": "/api/v1/payments",
  "code": "IDEMPOTENCY_KEY_REUSED"
}
```

Dix requêtes identiques envoyées au même instant : une réponse `201`, neuf réponses `409`.

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Une requête identique est en cours de traitement. Réessayez dans un instant.",
  "instance": "/api/v1/payments",
  "code": "CONCURRENT_REQUEST"
}
```

### Règles à suivre

- **Une clé par tentative de paiement**, générée **avant** le premier envoi et **enregistrée** chez vous avec la commande. Un UUID convient : `6f1c2a9e-…`.
- **En cas de doute, renvoyez la même requête avec la même clé** : délai dépassé, connexion coupée, réponse `5xx` ou `409 CONCURRENT_REQUEST`. Vous récupérerez le paiement existant ou il sera créé, jamais deux fois.
- **Ne générez une nouvelle clé que pour un nouveau paiement**, par exemple quand le client relance un paiement après un échec (`FAILED`).
- Deux requêtes sont « identiques » si `amount`, `provider`, `payerPhone` et `merchantReference` le sont. Changer l'un d'eux avec la même clé donne un `422`.
- Les clés n'expirent pas : une clé utilisée renverra toujours le même paiement.
- Les clés sont **propres à votre compte** : un autre marchand qui utilise la même valeur n'interfère pas avec vous.

---

## 7. Suivre un paiement

```
GET /api/v1/payments/{id}
```

La réponse a le même format qu'à la création. Elle évolue ainsi :

**Juste après la création** — `providerReference` vaut `null`.

**Environ une seconde plus tard** — la demande est sur le téléphone du client :

```json
{
  "id": "a51ba466-6423-460f-b1cd-d1b39bdda3a1",
  "amount": 5000,
  "currency": "XOF",
  "provider": "TMONEY",
  "merchantReference": "CMD-1042",
  "providerReference": "TM-07b50d25-71f4-443c-ad5b-768af818e828",
  "status": "PENDING",
  "createdAt": "2026-12-02T09:38:25.932327Z",
  "updatedAt": "2026-12-02T09:38:26.339434Z"
}
```

**Après la validation du client** :

```json
{
  "id": "a51ba466-6423-460f-b1cd-d1b39bdda3a1",
  "providerReference": "TM-07b50d25-71f4-443c-ad5b-768af818e828",
  "status": "SUCCESS",
  "updatedAt": "2026-12-02T09:38:29.441149Z",
  "...": "…"
}
```

### Combien de temps attendre ?

| Situation | Délai typique |
|---|---|
| Transmission à l'opérateur (`providerReference` renseignée) | moins d'une seconde |
| Validation par le client | le temps qu'il saisisse son code : de quelques secondes à quelques minutes |
| Opérateur injoignable | Nexus Pay fait 5 tentatives espacées de 2, 4, 8 et 16 s, puis passe le paiement en `FAILED` : entre 30 s et 1 min 20 environ |
| Refus explicite de l'opérateur (numéro inconnu…) | `FAILED` dès la première tentative, en quelques secondes |
| Client qui ne valide jamais | **le paiement reste `PENDING`**, sans limite (voir [§ 2](#2-à-lire-avant-de-commencer--ce-que-lapi-ne-fait-pas-encore)) |

Une stratégie raisonnable (à adapter à votre parcours d'achat) :

1. Interrogez toutes les **2 secondes** pendant la première minute, en affichant au client « Validez le paiement sur votre téléphone ».
2. Puis toutes les **10 secondes** jusqu'à **5 minutes**.
3. Au-delà, considérez le paiement comme « non confirmé » dans votre interface, et vérifiez-le encore plus tard (par exemple par une tâche planifiée) : il peut toujours aboutir.

Arrêtez d'interroger dès que le statut est `SUCCESS` ou `FAILED` : il ne changera plus.

### Réponses possibles

| Statut HTTP | Cas |
|---|---|
| `200` | Paiement trouvé |
| `404`, code `NOT_FOUND` | Aucun paiement avec cet identifiant **pour votre compte** (inexistant, ou appartenant à un autre marchand) |
| `401`, code `UNAUTHORIZED` | Clé d'API absente ou invalide |
| `400`, code `VALIDATION_ERROR` | L'identifiant n'est pas un UUID |

```json
{
  "type": "about:blank",
  "title": "Not Found",
  "status": 404,
  "detail": "Paiement introuvable : 00000000-0000-0000-0000-000000000000",
  "instance": "/api/v1/payments/00000000-0000-0000-0000-000000000000",
  "code": "NOT_FOUND"
}
```

---

## 8. Consulter l'historique d'un paiement

```
GET /api/v1/payments/{id}/audit
```

Renvoie les étapes du paiement, de la plus ancienne à la plus récente. Utile pour comprendre un litige ou un échec.

```json
[
  {
    "occurredAt": "2026-12-02T09:38:25.965106Z",
    "action": "PAYMENT_CREATED",
    "details": "provider=TMONEY amount=5000 XOF"
  },
  {
    "occurredAt": "2026-12-02T09:38:26.339696Z",
    "action": "PROVIDER_INITIATED",
    "details": "reference=TM-07b50d25-71f4-443c-ad5b-768af818e828 tentative=1"
  },
  {
    "occurredAt": "2026-12-02T09:38:29.441305Z",
    "action": "PAYMENT_SUCCESS",
    "details": "via webhook TMONEY"
  }
]
```

| `action` | Signification |
|---|---|
| `PAYMENT_CREATED` | Paiement enregistré |
| `PROVIDER_INITIATED` | Demande acceptée par l'opérateur |
| `PROVIDER_INITIATION_FAILED` | Échec d'une tentative de transmission ; une nouvelle tentative suit |
| `PAYMENT_SUCCESS` | Paiement réussi |
| `PAYMENT_FAILED` | Paiement échoué (refus, ou opérateur injoignable après 5 tentatives) |
| `WEBHOOK_CONFLICT` | L'opérateur a envoyé une notification contradictoire, ignorée : le statut affiché reste valable |

Le champ `details` est un texte destiné à un humain : son contenu peut changer. Appuyez votre code sur `action` uniquement.

---

## 9. Erreurs

Toutes les erreurs suivent le format standard [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457) (`Content-Type: application/problem+json`), avec un champ `code` en plus :

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "payerPhone n'appartient pas au réseau FLOOZ (préfixes acceptés : 78, 79, 96, 97, 98, 99)",
  "instance": "/api/v1/payments",
  "code": "VALIDATION_ERROR"
}
```

**Programmez sur `code`, jamais sur `detail`.** `detail` est un texte destiné à un humain : sa formulation peut changer, et une partie dépend de la langue configurée sur le serveur.

| `code` | HTTP | Cause | Que faire |
|---|---|---|---|
| `UNAUTHORIZED` | 401 | Clé d'API absente, invalide, ou compte désactivé | Vérifier l'en-tête `Authorization` ; si la clé est correcte, contacter l'équipe Nexus Pay. **Ne pas réessayer en boucle.** |
| `VALIDATION_ERROR` | 400 | Champ absent, vide ou invalide ; numéro hors du réseau de l'opérateur ; identifiant mal formé. `detail` nomme le ou les champs en cause. | Corriger la requête. **Ne pas réessayer telle quelle.** |
| `MALFORMED_JSON` | 400 | JSON illisible, opérateur inconnu, montant décimal ou non numérique | Corriger la requête |
| `MISSING_HEADER` | 400 | En-tête `Idempotency-Key` absent | Ajouter l'en-tête |
| `NOT_FOUND` | 404 | Paiement inexistant, ou d'un autre marchand | Vérifier l'identifiant et la clé d'API utilisée |
| `CONCURRENT_REQUEST` | 409 | Une requête avec la même clé est en cours | **Réessayer avec la même clé** après une courte attente (1 s) |
| `IDEMPOTENCY_KEY_REUSED` | 422 | Même clé, corps différent | Erreur de votre côté : une clé a été réutilisée pour un autre paiement |
| `PROVIDER_UNAVAILABLE` | 422 | Opérateur non configuré sur ce serveur | Contacter l'équipe Nexus Pay |
| — | 5xx | Erreur du serveur | **Réessayer avec la même clé**, en espaçant les tentatives |

Exemples de messages de validation :

| Requête | `detail` |
|---|---|
| `"payerPhone": "90123456"` | `payerPhone doit être au format +228XXXXXXXX` |
| `FLOOZ` avec un numéro en 90 | `payerPhone n'appartient pas au réseau FLOOZ (préfixes acceptés : 78, 79, 96, 97, 98, 99)` |
| `"amount": 0` et pas de `merchantReference` | `merchantReference ne doit pas être vide, amount doit être supérieur à 0` (ordre variable) |
| `"amount": 5000.5` | `amount doit être un nombre entier` |
| `"provider": "WAVE"` | `provider doit valoir TMONEY ou FLOOZ` |
| `GET /api/v1/payments/pas-un-uuid` | `id doit être un identifiant UUID` |

---

## 10. Recommandations d'intégration

**Appelez l'API depuis votre serveur, jamais depuis le navigateur ou l'application du client.** La clé d'API donne accès à tous les paiements de votre compte : elle ne doit jamais quitter votre serveur.

**Enregistrez avant d'appeler.** Créez la commande chez vous avec sa clé d'idempotence, *puis* appelez l'API, *puis* enregistrez l'`id` reçu. Si votre serveur redémarre entre deux étapes, vous pourrez reprendre avec la même clé.

**Réessayez avec la même clé**, jamais avec une nouvelle, tant que vous n'avez pas obtenu de réponse claire (`201`, `200` ou une erreur `4xx` autre que `409`). Espacez les tentatives : 1 s, 2 s, 4 s, 8 s…

**Ne considérez une commande comme payée qu'au statut `SUCCESS`.** Ni le `201`, ni la présence d'une `providerReference` ne prouvent que le client a payé.

**Vérifiez le montant** du paiement `SUCCESS` avant de livrer : comparez `amount` à celui de la commande.

**Prévoyez le cas `PENDING` prolongé** dans votre interface : un client peut ignorer la demande sur son téléphone. Proposez-lui de relancer un **nouveau** paiement (nouvelle clé), et continuez de vérifier l'ancien : les deux pourraient aboutir. Si cela arrive, vous devrez rembourser l'un d'eux par vos propres moyens (l'API ne le permet pas encore).

**Gardez votre propre trace** : `id`, `Idempotency-Key`, `merchantReference` et statut final. Elle servira au rapprochement comptable.

---

## 11. Liste de contrôle avant la mise en production

- [ ] Chaque tentative de paiement a sa propre `Idempotency-Key`, enregistrée **avant** l'appel.
- [ ] Les erreurs réseau, les délais dépassés, les `5xx` et les `409` sont réessayés **avec la même clé**.
- [ ] Les erreurs `400` et `422` ne sont **pas** réessayées telles quelles.
- [ ] Le code s'appuie sur `code` et `status`, jamais sur le texte de `detail`.
- [ ] Les montants envoyés sont des entiers en F CFA.
- [ ] Le numéro est normalisé en `+228XXXXXXXX` et cohérent avec l'opérateur choisi.
- [ ] L'`id` de chaque paiement est conservé.
- [ ] La commande n'est livrée qu'au statut `SUCCESS`, après vérification du montant.
- [ ] Le cas d'un paiement qui reste `PENDING` est prévu dans l'interface.
- [ ] L'API n'est appelée que depuis votre serveur.
- [ ] La clé d'API est rangée dans un gestionnaire de secrets ou une variable d'environnement, absente du code source et de Git.
- [ ] Une réponse `401` déclenche une alerte chez vous, pas une boucle de nouvelles tentatives.

---

## 12. Tester en local

Prérequis : Docker et Java 21.

```bash
docker compose up -d postgres     # base de données
./mvnw spring-boot:run            # API sur http://localhost:8080
```

Si le port 5432 est déjà pris sur votre machine : `NEXUSPAY_DB_PORT=5436 docker compose up -d postgres` (ou un autre port libre), puis `DB_URL=jdbc:postgresql://localhost:5436/nexuspay ./mvnw spring-boot:run`.

Créez ensuite un compte de test, qui vous donne une clé d'API :

```bash
./mvnw -q package -DskipTests
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --creer-marchand="Ma boutique de test"
```

```
Marchand créé : Ma boutique de test
  identifiant           : e6b5e107-…
  clé d'API             : np_…
  secret de notification: whsec_…
  URL de notification   : (aucune)
```

La commande s'arrête d'elle-même, sans démarrer de serveur. Ajoutez la même variable `DB_URL` si vous avez changé de port. Puis :

```bash
export NEXUSPAY_API_KEY="np_…"     # la clé affichée
```

En local, les opérateurs sont **simulés** : la demande est « transmise » immédiatement, mais aucun client ne la validera, et le paiement reste `PENDING`. Pour simuler la validation du client, envoyez la notification que l'opérateur enverrait, signée avec le secret de développement :

```bash
REF="TM-07b50d25-71f4-443c-ad5b-768af818e828"     # providerReference lue par GET
CORPS="{\"providerReference\": \"$REF\", \"status\": \"SUCCESS\"}"   # ou FAILED
SIGNATURE=$(printf '%s' "$CORPS" | openssl dgst -sha256 -hmac dev-tmoney-secret -hex | awk '{print $NF}')

curl -X POST http://localhost:8080/api/v1/webhooks/tmoney \
  -H "Content-Type: application/json" \
  -H "X-NexusPay-Signature: $SIGNATURE" \
  -d "$CORPS"
```

Pour Flooz : `/api/v1/webhooks/flooz` et le secret `dev-flooz-secret`.

Ces points d'entrée `/api/v1/webhooks/*` sont **réservés aux opérateurs** : en production, votre intégration ne doit jamais les appeler. Ils ne servent ici qu'à simuler le client.
