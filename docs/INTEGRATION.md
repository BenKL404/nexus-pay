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
8. [Recevoir les notifications](#8-recevoir-les-notifications)
9. [Consulter l'historique d'un paiement](#9-consulter-lhistorique-dun-paiement)
10. [Erreurs](#10-erreurs)
11. [Recommandations d'intégration](#11-recommandations-dintégration)
12. [Liste de contrôle avant la mise en production](#12-liste-de-contrôle-avant-la-mise-en-production)
13. [Tester en local](#13-tester-en-local)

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
      │◀── notification signée ───│                                  │                     │
      │    SUCCESS ou FAILED      │                                  │                     │
```

1. Vous **créez** le paiement avec le montant, l'opérateur et le numéro du client.
2. Nexus Pay transmet la demande à l'opérateur, en arrière-plan.
3. Le client reçoit une demande de validation sur son téléphone et la valide (ou la refuse).
4. Nexus Pay vous **notifie** l'issue (`SUCCESS` ou `FAILED`) sur votre URL ([§ 8](#8-recevoir-les-notifications)). Vous pouvez aussi **consulter** le paiement à tout moment ([§ 7](#7-suivre-un-paiement)).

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
| **URL de notification non modifiable par l'API** | Pour la changer, demandez-le à l'équipe Nexus Pay ([§ 8](#8-recevoir-les-notifications)). |
| **Clé d'API renouvelable seulement sur demande** | La clé ne se change pas par l'API : demandez-en une nouvelle à l'équipe Nexus Pay ([§ 4](#4-sauthentifier)). |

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
| `FAILED` | Le client a refusé, l'opérateur a refusé, l'opérateur est resté injoignable, **le client n'a pas validé dans les 30 minutes** (expiration, voir ci-dessous), ou **vous avez annulé le paiement** ([§ 7](#annuler-un-paiement-en-attente)) | **Non, définitif** |

Un paiement passe toujours de `PENDING` à `SUCCESS` ou à `FAILED`, une seule fois. Un statut final ne change plus jamais.

### Expiration

Un paiement transmis à l'opérateur que le client n'a **pas validé dans les 30 minutes** suivant sa création passe en `FAILED`. Son champ `expiredAt` indique alors la date d'expiration ; il vaut `null` pour tout autre paiement, ce qui permet de distinguer une expiration d'un refus. Vous recevez la notification `payment.failed` comme pour tout échec. Un paiement expiré (capturé avec un délai réduit à 20 secondes, d'où l'écart entre `createdAt` et `expiredAt`) :

```json
{
  "id": "69947948-24dd-4d20-9ae3-8e1bd29c9479",
  "amount": 5000,
  "currency": "XOF",
  "provider": "TMONEY",
  "merchantReference": "CMD-1043",
  "providerReference": "TM-470cf290-ca72-4607-b91a-50d15cdb7880",
  "status": "FAILED",
  "createdAt": "2026-12-06T20:21:24.731051Z",
  "updatedAt": "2026-12-06T20:21:45.069339Z",
  "expiredAt": "2026-12-06T20:21:45.069339Z",
  "cancelledAt": null
}
```

Si, exceptionnellement, l'opérateur confirme un paiement *après* son expiration, le paiement **reste `FAILED`** : la promesse de statut définitif est tenue. L'anomalie est signalée à l'équipe Nexus Pay, qui se charge du remboursement du client.

### Dates

Les dates sont au format ISO 8601, en UTC (suffixe `Z`) : `2026-12-07T15:25:43.576426Z`.

Les dates sont à la microseconde, et une même date s'écrit toujours de la même façon, dans la réponse à une création comme dans une consultation ultérieure. Le nombre de chiffres après la virgule peut toutefois varier (6, 3 ou aucun quand les derniers valent zéro) : comparez les dates en les lisant comme des dates, jamais comme du texte.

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
| **Secret de notification** | `whsec_` suivi de 43 caractères. Il sert à vérifier que les notifications viennent bien de Nexus Pay ([§ 8](#8-recevoir-les-notifications)). |

Ces deux valeurs ne vous sont communiquées **qu'une seule fois**. Nexus Pay ne conserve qu'une empreinte de votre clé, pas la clé elle-même : personne ne pourra vous la renvoyer.

### Protéger la clé

- **Utilisez-la uniquement depuis votre serveur.** Placée dans une page web ou une application mobile, n'importe qui pourrait l'extraire.
- **Rangez-la dans un gestionnaire de secrets ou une variable d'environnement**, jamais dans le code source ni dans un dépôt Git.
- **En cas de fuite, prévenez immédiatement l'équipe Nexus Pay** : la clé donne accès à tous les paiements de votre compte. L'équipe vous remet une nouvelle clé ; l'ancienne est refusée (`401`) dès cet instant : déployez la nouvelle aussitôt. L'équipe peut aussi désactiver le compte, puis le réactiver. Un compte désactivé continue de recevoir les notifications de ses paiements en cours.
- **Pour changer de clé sans interruption** (rotation régulière, départ d'un employé…), demandez une nouvelle clé **avec une période de transition**, de 30 jours au plus : l'ancienne et la nouvelle fonctionnent toutes les deux jusqu'à la date indiquée par l'équipe, puis l'ancienne est refusée. Déployez la nouvelle clé pendant cette période.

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
Location: /api/v1/payments/860988d6-c515-4f63-8b35-d1a9c2a359cd
Content-Type: application/json
```

```json
{
  "id": "860988d6-c515-4f63-8b35-d1a9c2a359cd",
  "amount": 5000,
  "currency": "XOF",
  "provider": "TMONEY",
  "merchantReference": "CMD-1042",
  "providerReference": null,
  "status": "PENDING",
  "createdAt": "2026-12-07T15:25:43.576426Z",
  "updatedAt": "2026-12-07T15:25:43.576426Z",
  "expiredAt": null,
  "cancelledAt": null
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
| `expiredAt` | Date d'expiration si le paiement a expiré ([§ 3](#expiration)), sinon `null`. |
| `cancelledAt` | Date d'annulation si vous avez annulé le paiement ([§ 7](#annuler-un-paiement-en-attente)), sinon `null`. |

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
  "id": "860988d6-c515-4f63-8b35-d1a9c2a359cd",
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
  "id": "860988d6-c515-4f63-8b35-d1a9c2a359cd",
  "amount": 5000,
  "currency": "XOF",
  "provider": "TMONEY",
  "merchantReference": "CMD-1042",
  "providerReference": "TM-5025b046-a3ea-4e01-af5d-418fd742bf70",
  "status": "PENDING",
  "createdAt": "2026-12-07T15:25:43.576426Z",
  "updatedAt": "2026-12-07T15:25:44.399344Z",
  "expiredAt": null,
  "cancelledAt": null
}
```

**Après la validation du client** :

```json
{
  "id": "860988d6-c515-4f63-8b35-d1a9c2a359cd",
  "providerReference": "TM-5025b046-a3ea-4e01-af5d-418fd742bf70",
  "status": "SUCCESS",
  "updatedAt": "2026-12-07T15:25:45.174433Z",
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
| Client qui ne valide jamais | `FAILED` par expiration, **30 minutes** après la création (`expiredAt` renseigné) |

Si vous recevez les notifications ([§ 8](#8-recevoir-les-notifications)), interroger reste utile pour afficher l'attente au client, et en secours si une notification n'arrive pas. Une stratégie raisonnable (à adapter à votre parcours d'achat) :

1. Interrogez toutes les **2 secondes** pendant la première minute, en affichant au client « Validez le paiement sur votre téléphone ».
2. Puis toutes les **10 secondes** jusqu'à **5 minutes**.
3. Au-delà, considérez le paiement comme « non confirmé » dans votre interface, et vérifiez-le encore plus tard (par exemple par une tâche planifiée) : il aboutit, ou expire au plus tard 30 minutes après sa création.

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

### Retrouver un paiement par votre référence de commande

Si vous avez perdu l'`id` d'un paiement (par exemple parce que votre serveur s'est arrêté entre l'appel et l'enregistrement de la réponse), retrouvez-le par la `merchantReference` que vous avez envoyée à la création :

```bash
curl "http://localhost:8080/api/v1/payments?merchantReference=CMD-2077" \
  -H "Authorization: Bearer $NEXUSPAY_API_KEY"
```

La réponse est **toujours une liste**, au même format que `GET /api/v1/payments/{id}` :

```json
[
  {
    "id": "c6a71d37-19e9-4ac5-8823-2390325e2791",
    "amount": 12500,
    "currency": "XOF",
    "provider": "FLOOZ",
    "merchantReference": "CMD-2077",
    "providerReference": "FZ-c340a859-cd61-43e1-8723-fef72f67f2e3",
    "status": "PENDING",
    "createdAt": "2026-12-06T20:38:37.341693Z",
    "updatedAt": "2026-12-06T20:38:37.764277Z",
    "expiredAt": null,
    "cancelledAt": null
  },
  {
    "id": "85495537-8138-44f7-879c-66b76c088e7f",
    "amount": 12500,
    "currency": "XOF",
    "provider": "FLOOZ",
    "merchantReference": "CMD-2077",
    "providerReference": "FZ-90d243a2-a4a5-4801-8697-7b35adaca74c",
    "status": "PENDING",
    "createdAt": "2026-12-06T20:38:35.769808Z",
    "updatedAt": "2026-12-06T20:38:36.698681Z",
    "expiredAt": null,
    "cancelledAt": null
  }
]
```

- Plusieurs paiements peuvent partager une référence : ici, le client a relancé le paiement de la commande avec une nouvelle clé d'idempotence. Vérifiez le statut de **chacun** avant de conclure.
- Ordre : du plus récent au plus ancien. Au plus **100** paiements.
- Aucun paiement avec cette référence : `200` avec une liste vide `[]`, jamais `404`.
- Seuls les paiements de **votre** compte sont renvoyés : la même référence chez un autre marchand n'apparaît pas.
- La référence doit correspondre exactement (casse comprise) ; encodez-la dans l'URL si elle contient des espaces ou des caractères spéciaux (`curl --get --data-urlencode "merchantReference=…"`).

Paramètre absent :

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "Paramètre obligatoire manquant : merchantReference",
  "instance": "/api/v1/payments",
  "code": "MISSING_PARAMETER"
}
```

### Annuler un paiement en attente

```
POST /api/v1/payments/{id}/cancel
```

Sans corps ni en-tête `Idempotency-Key`. Un paiement encore `PENDING` passe en `FAILED`, avec la date d'annulation dans `cancelledAt` ; vous recevez la notification `payment.failed` comme pour tout échec. Exemple, réponse `200` :

```bash
curl -X POST http://localhost:8080/api/v1/payments/703bad3e-a46e-46a9-a2bd-e8e4437e595f/cancel \
  -H "Authorization: Bearer $NEXUSPAY_API_KEY"
```

```json
{
  "id": "703bad3e-a46e-46a9-a2bd-e8e4437e595f",
  "amount": 5000,
  "currency": "XOF",
  "provider": "TMONEY",
  "merchantReference": "CMD-1042",
  "providerReference": "TM-4340ab76-ee4e-4270-83a5-8f5e3aacd663",
  "status": "FAILED",
  "createdAt": "2026-12-07T15:25:45.212244Z",
  "updatedAt": "2026-12-07T15:25:48.226711Z",
  "expiredAt": null,
  "cancelledAt": "2026-12-07T15:25:48.226711Z"
}
```

- **Sans risque à rejouer** : annuler un paiement déjà annulé renvoie `200` et le même paiement, sans rien modifier.
- **Paiement déjà terminé** (`SUCCESS`, ou `FAILED` pour une autre raison) : `409`, code `INVALID_TRANSITION`. Son statut ne change pas.

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Le paiement est déjà SUCCESS et ne peut plus changer.",
  "instance": "/api/v1/payments/4dad84ac-f4d8-4618-a5cb-1da9f08c29cd/cancel",
  "code": "INVALID_TRANSITION"
}
```

**Ce que l'annulation ne fait pas** : les opérateurs ne permettent pas de retirer une demande déjà affichée sur le téléphone du client (`providerReference` renseignée). Nexus Pay cesse d'attendre, mais le client peut encore la valider. Dans ce cas, le paiement **reste `FAILED`**, et l'équipe Nexus Pay est alertée et rembourse le client (trace `LATE_SUCCESS_AFTER_CANCELLATION` dans l'historique, [§ 9](#9-consulter-lhistorique-dun-paiement)). Annulé avant d'avoir été transmis (`providerReference` nulle), un paiement n'atteint jamais le client.

### Rembourser un paiement réussi

```
POST /api/v1/payments/{id}/refunds
```

Un paiement `SUCCESS` se rembourse **en tout ou en partie**, en une ou plusieurs fois. Le paiement, lui, reste `SUCCESS` : chaque remboursement a son propre identifiant et son propre statut.

| Élément | Règle |
|---|---|
| En-tête `Idempotency-Key` | **Obligatoire**, comme à la création d'un paiement ([§ 6](#6-rejouer-une-requête-sans-risque--lidempotence)) : rejouez avec la même clé en cas de doute, le client ne sera jamais remboursé deux fois. Une clé déjà utilisée pour créer un paiement peut resservir ici. |
| `amount` | Obligatoire, entier strictement positif, en francs CFA. La somme des remboursements réussis ou en cours ne dépasse jamais le montant du paiement. |
| `reason` | Facultatif, 140 caractères au plus. Pour vous : renvoyé tel quel, jamais transmis à l'opérateur. |

Exemple, réponse `201 Created` :

```bash
curl -X POST http://localhost:8080/api/v1/payments/56a3b8ae-4e9a-4dd7-b721-86d1bf4a6f1d/refunds \
  -H "Authorization: Bearer $NEXUSPAY_API_KEY" \
  -H "Idempotency-Key: 6f0d0a52-2d1e-4a8b-9a33-0b7e6c9e1f10" \
  -H "Content-Type: application/json" \
  -d '{"amount": 2000, "reason": "Article retourné"}'
```

```
HTTP/1.1 201
Location: /api/v1/payments/56a3b8ae-4e9a-4dd7-b721-86d1bf4a6f1d/refunds/f0bb4c14-4b71-4fdf-878e-6af2841c156e
```

```json
{
  "id": "f0bb4c14-4b71-4fdf-878e-6af2841c156e",
  "paymentId": "56a3b8ae-4e9a-4dd7-b721-86d1bf4a6f1d",
  "amount": 2000,
  "currency": "XOF",
  "reason": "Article retourné",
  "providerReference": null,
  "status": "PENDING",
  "createdAt": "2026-12-07T15:25:51.312962Z",
  "updatedAt": "2026-12-07T15:25:51.312962Z",
  "completedAt": null
}
```

Comme pour un paiement, un `201` signifie que la demande est **enregistrée** : l'opérateur est contacté juste après, en général dans la seconde. Le même appel rejoué avec la même clé répond `200` avec l'en-tête `Idempotent-Replayed: true` et le même remboursement.

| `status` | Signification |
|---|---|
| `PENDING` | Demande enregistrée, en cours de transmission à l'opérateur |
| `SUCCESS` | Remboursement accepté par l'opérateur (`providerReference` et `completedAt` renseignés) — **définitif** |
| `FAILED` | Refusé par l'opérateur, ou opérateur injoignable après 5 tentatives (environ 1 minute) — **définitif** ; son montant redevient remboursable, vous pouvez refaire une demande |

Vous recevez la notification `refund.succeeded` ou `refund.failed` ([§ 8](#8-recevoir-les-notifications)). Pour interroger :

```
GET /api/v1/payments/{id}/refunds               liste, du plus ancien au plus récent
GET /api/v1/payments/{id}/refunds/{refundId}    un remboursement
```

Le même remboursement, une seconde plus tard :

```json
[
  {
    "id": "f0bb4c14-4b71-4fdf-878e-6af2841c156e",
    "paymentId": "56a3b8ae-4e9a-4dd7-b721-86d1bf4a6f1d",
    "amount": 2000,
    "currency": "XOF",
    "reason": "Article retourné",
    "providerReference": "TMR-ec167a9d-74cc-47d4-9eec-c9823ed57119",
    "status": "SUCCESS",
    "createdAt": "2026-12-07T15:25:51.312962Z",
    "updatedAt": "2026-12-07T15:25:51.577957Z",
    "completedAt": "2026-12-07T15:25:51.577957Z"
  }
]
```

Refus possibles :

| Cas | Réponse |
|---|---|
| Montant supérieur au reste remboursable | `422`, code `REFUND_AMOUNT_EXCEEDED` |
| Paiement `PENDING` ou `FAILED` | `409`, code `REFUND_NOT_ALLOWED` (un paiement `PENDING` s'annule) |
| `amount` absent, nul ou négatif ; `reason` trop long | `400`, code `VALIDATION_ERROR` |
| Paiement inexistant ou d'un autre marchand | `404`, code `NOT_FOUND` |

```json
{
  "type": "about:blank",
  "title": "Unprocessable Entity",
  "status": 422,
  "detail": "Montant demandé (4000) supérieur au montant encore remboursable (3000).",
  "instance": "/api/v1/payments/56a3b8ae-4e9a-4dd7-b721-86d1bf4a6f1d/refunds",
  "code": "REFUND_AMOUNT_EXCEEDED"
}
```

Un paiement `FAILED` pour lequel le client a malgré tout été débité (validation après expiration ou après annulation) ne se rembourse pas par l'API : l'équipe Nexus Pay s'en charge, comme indiqué plus haut.

---

## 8. Recevoir les notifications

Quand un paiement atteint son statut final, Nexus Pay envoie un `POST` à **l'URL de notification de votre compte**, indiquée à sa création. L'équipe Nexus Pay peut la changer à votre demande : le changement est immédiat, et les notifications encore en attente de nouvelle tentative partent vers la nouvelle URL. Si votre compte n'en a pas, aucune notification n'est envoyée : vous devez interroger le paiement ([§ 7](#7-suivre-un-paiement)).

Une notification est envoyée **une fois par paiement**, quand il devient `SUCCESS` ou `FAILED`, quelle qu'en soit la cause : validation ou refus du client, refus de l'opérateur, opérateur injoignable, expiration, annulation. Et **une fois par remboursement**, quand il devient `SUCCESS` ou `FAILED` ([§ 7](#rembourser-un-paiement-réussi)).

### Ce que vous recevez

Une vraie notification, telle que reçue (capturée le 7 décembre 2026, signature vérifiée avec le secret du compte) :

```
POST /notifications HTTP/1.1
Content-Length: 450
Host: 127.0.0.1:8092
Content-Type: application/json
Idempotency-Key: 0c1c7338-2e33-4cd3-8eb0-fe122ab923b8
User-Agent: NexusPay-Notifications/1
X-NexusPay-Event-Id: 0c1c7338-2e33-4cd3-8eb0-fe122ab923b8
X-NexusPay-Event-Type: payment.succeeded
X-NexusPay-Signature: v1=53ce2a138830b396527326fde3e5494f863099dbbd3f1686bb72ebe82aafa919
X-NexusPay-Timestamp: 1796657145
```

```json
{
  "id": "0c1c7338-2e33-4cd3-8eb0-fe122ab923b8",
  "type": "payment.succeeded",
  "createdAt": "2026-12-07T15:25:45.180428Z",
  "data": {
    "id": "860988d6-c515-4f63-8b35-d1a9c2a359cd",
    "amount": 5000,
    "currency": "XOF",
    "provider": "TMONEY",
    "merchantReference": "CMD-1042",
    "providerReference": "TM-5025b046-a3ea-4e01-af5d-418fd742bf70",
    "status": "SUCCESS",
    "createdAt": "2026-12-07T15:25:43.576426Z",
    "updatedAt": "2026-12-07T15:25:45.174433Z",
    "expiredAt": null,
    "cancelledAt": null
  }
}
```

Une notification de remboursement a la même forme ; `data` est le remboursement :

```
POST /notifications HTTP/1.1
Content-Length: 487
Host: 127.0.0.1:8092
Content-Type: application/json
Idempotency-Key: 0de05b46-764b-4d2a-8853-213aabb78d56
User-Agent: NexusPay-Notifications/1
X-NexusPay-Event-Id: 0de05b46-764b-4d2a-8853-213aabb78d56
X-NexusPay-Event-Type: refund.succeeded
X-NexusPay-Signature: v1=be62469859236b37778abc0b398e0130dc49b11e8225eb2478344aee6f3fc71e
X-NexusPay-Timestamp: 1796657151
```

```json
{
  "id": "0de05b46-764b-4d2a-8853-213aabb78d56",
  "type": "refund.succeeded",
  "createdAt": "2026-12-07T15:25:51.588627Z",
  "data": {
    "id": "f0bb4c14-4b71-4fdf-878e-6af2841c156e",
    "paymentId": "56a3b8ae-4e9a-4dd7-b721-86d1bf4a6f1d",
    "amount": 2000,
    "currency": "XOF",
    "reason": "Article retourné",
    "providerReference": "TMR-ec167a9d-74cc-47d4-9eec-c9823ed57119",
    "status": "SUCCESS",
    "createdAt": "2026-12-07T15:25:51.312962Z",
    "updatedAt": "2026-12-07T15:25:51.577957Z",
    "completedAt": "2026-12-07T15:25:51.577957Z"
  }
}
```

Le corps est présenté indenté pour la lecture ; il arrive **sur une seule ligne, sans espaces**. Vérifiez la signature sur les octets reçus, jamais sur un JSON relu puis réécrit : le moindre espace changerait la signature.

| Champ ou en-tête | Description |
|---|---|
| `id`, `X-NexusPay-Event-Id`, `Idempotency-Key` | Identifiant de **l'événement** (pas du paiement), identique à chaque tentative d'envoi |
| `type`, `X-NexusPay-Event-Type` | `payment.succeeded`, `payment.failed`, `refund.succeeded` ou `refund.failed` |
| `data` | Pour `payment.*` : le paiement, au même format que `GET /api/v1/payments/{id}`. Pour `refund.*` : le remboursement, au même format que `GET /api/v1/payments/{id}/refunds/{refundId}` (son `paymentId` désigne le paiement). Toujours au moment de l'événement |
| `X-NexusPay-Timestamp` | Date de signature, en secondes Unix |
| `X-NexusPay-Signature` | `v1=` suivi de la signature (voir ci-dessous) |

### Vérifier la signature — obligatoire

N'importe qui peut envoyer une requête à votre URL. **Avant de livrer une commande, vérifiez que la notification vient bien de Nexus Pay** :

1. Lisez le corps **en octets bruts**, avant tout décodage JSON : la signature porte sur ces octets exacts.
2. Calculez `HMAC-SHA256(secret de notification, horodatage + "." + corps)` en hexadécimal, et préfixez-le de `v1=`.
3. `X-NexusPay-Signature` peut contenir **plusieurs signatures séparées par des virgules** (pendant le renouvellement de votre secret, voir ci-dessous). Acceptez la notification si **l'une d'elles** est égale à la vôtre. Comparez chacune **en temps constant** (`hmac.compare_digest`, `crypto.timingSafeEqual`…), jamais avec `==`, et **ne comparez jamais l'en-tête entier** : votre vérification échouerait pendant un renouvellement.
4. Refusez une notification dont l'horodatage a plus de **5 minutes** d'écart avec votre horloge : sinon, une notification interceptée pourrait être rejouée plus tard.

Si la vérification échoue, répondez `401` et ne faites rien.

### Renouveler votre secret

Demandez un nouveau secret à l'équipe Nexus Pay, par exemple s'il a fuité ou à intervalle régulier. Deux possibilités :

- **avec une période de transition** (30 jours au plus) : jusqu'à la date indiquée par l'équipe, chaque notification porte **deux** signatures, avec le nouveau secret puis avec l'ancien :

  ```
  X-NexusPay-Signature: v1=<signature avec le nouveau secret>,v1=<signature avec l'ancien secret>
  ```

  Remplacez le secret dans votre configuration quand vous voulez pendant cette période : avant comme après le remplacement, l'une des deux signatures correspond. Ensuite, seul le nouveau secret signe ;
- **sans transition** (fuite) : seul le nouveau secret signe, dès le renouvellement. Les notifications que vous refusez entre-temps sont renvoyées automatiquement ; elles seront acceptées une fois le nouveau secret configuré.

### Répondre

- Répondez par un statut **`2xx` en moins de 10 secondes**. Traitez la commande ensuite (file de tâches), pas pendant la requête.
- **Ignorez les doublons** : une même notification peut arriver plusieurs fois, avec le même `id`. Si vous l'avez déjà traitée, répondez quand même `2xx`.
- Toute autre réponse, ou aucune réponse en 10 secondes, déclenche une nouvelle tentative : **8 tentatives sur environ 21 minutes** (10 s, 20 s, 40 s… entre elles). Ensuite Nexus Pay abandonne ; le paiement, lui, reste valable et consultable par `GET`.
- Les redirections (`3xx`) ne sont pas suivies : donnez l'URL définitive.
- L'URL doit être en **`https`** et son nom d'hôte se résoudre en **adresses publiques** uniquement : une URL en `http`, ou vers une adresse privée, de boucle locale ou de lien local, est refusée à l'enregistrement. Le contrôle est refait avant chaque envoi : si votre nom d'hôte se résout un jour vers une telle adresse, ou ne se résout plus, la notification n'est pas envoyée et compte comme une tentative échouée.

### Exemple complet : Python

Sans dépendance, avec la bibliothèque standard. Ce code a été exécuté tel quel contre Nexus Pay, y compris les cas de signature falsifiée, de notification trop ancienne et de doublon.

```python
import hashlib
import hmac
import json
import os
import time
from http.server import BaseHTTPRequestHandler, HTTPServer

SECRET = os.environ["NEXUSPAY_NOTIFICATION_SECRET"].encode()
TOLERANCE_SECONDES = 300          # refuser une notification signée il y a plus de 5 minutes
deja_traites = set()              # en production : une table en base, pas la mémoire


def signature_valide(horodatage: str, corps: bytes, en_tete: str) -> bool:
    attendue = "v1=" + hmac.new(SECRET, horodatage.encode() + b"." + corps, hashlib.sha256).hexdigest()
    # Plusieurs signatures possibles pendant un renouvellement du secret : une seule doit correspondre.
    return any(hmac.compare_digest(attendue, s.strip()) for s in en_tete.split(","))   # temps constant


class Notifications(BaseHTTPRequestHandler):
    def do_POST(self):
        corps = self.rfile.read(int(self.headers["Content-Length"]))   # octets bruts, avant tout décodage JSON
        horodatage = self.headers.get("X-NexusPay-Timestamp", "")
        signature = self.headers.get("X-NexusPay-Signature", "")

        if (not horodatage.isdigit()
                or abs(time.time() - int(horodatage)) > TOLERANCE_SECONDES
                or not signature_valide(horodatage, corps, signature)):
            self.send_response(401)
            self.end_headers()
            return

        evenement = json.loads(corps)
        if evenement["id"] not in deja_traites:          # doublon : déjà traité, on répond 2xx sans rien refaire
            deja_traites.add(evenement["id"])
            paiement = evenement["data"]
            print(evenement["type"], paiement["id"], paiement["status"], paiement["amount"], flush=True)

        self.send_response(204)
        self.end_headers()


HTTPServer(("127.0.0.1", 8090), Notifications).serve_forever()
```

### Exemple complet : Node.js

```javascript
const http = require("node:http");
const crypto = require("node:crypto");

const SECRET = process.env.NEXUSPAY_NOTIFICATION_SECRET;
const TOLERANCE_SECONDES = 300;       // refuser une notification signée il y a plus de 5 minutes
const dejaTraites = new Set();        // en production : une table en base, pas la mémoire

function signatureValide(horodatage, corps, enTete) {
  const attendue = Buffer.from("v1=" + crypto.createHmac("sha256", SECRET)
    .update(horodatage + ".").update(corps).digest("hex"));
  // Plusieurs signatures possibles pendant un renouvellement du secret : une seule doit correspondre.
  return (enTete || "").split(",").some((s) => {
    const b = Buffer.from(s.trim());
    return b.length === attendue.length && crypto.timingSafeEqual(attendue, b);   // temps constant
  });
}

http.createServer((req, res) => {
  const morceaux = [];
  req.on("data", (m) => morceaux.push(m));
  req.on("end", () => {
    const corps = Buffer.concat(morceaux);              // octets bruts, avant tout décodage JSON
    const horodatage = req.headers["x-nexuspay-timestamp"] || "";

    if (!/^\d+$/.test(horodatage)
        || Math.abs(Date.now() / 1000 - Number(horodatage)) > TOLERANCE_SECONDES
        || !signatureValide(horodatage, corps, req.headers["x-nexuspay-signature"])) {
      res.writeHead(401).end();
      return;
    }

    const evenement = JSON.parse(corps);
    if (!dejaTraites.has(evenement.id)) {               // doublon : déjà traité, on répond 2xx sans rien refaire
      dejaTraites.add(evenement.id);
      const paiement = evenement.data;
      console.log(evenement.type, paiement.id, paiement.status, paiement.amount);
    }
    res.writeHead(204).end();
  });
}).listen(8091, "127.0.0.1");
```

Dans les deux exemples, `deja_traites` / `dejaTraites` est un ensemble en mémoire, perdu au redémarrage : en production, enregistrez les identifiants d'événements traités dans votre base de données.

### Historique

Une notification délivrée apparaît dans l'historique du paiement ([§ 9](#9-consulter-lhistorique-dun-paiement)) sous `MERCHANT_NOTIFIED` ; une notification abandonnée, sous `MERCHANT_NOTIFICATION_FAILED`.

---

## 9. Consulter l'historique d'un paiement

```
GET /api/v1/payments/{id}/audit
```

Renvoie les étapes du paiement, de la plus ancienne à la plus récente. Utile pour comprendre un litige ou un échec.

```json
[
  {
    "occurredAt": "2026-12-07T15:25:43.604296Z",
    "action": "PAYMENT_CREATED",
    "details": "merchant=f0c0e320-67ab-4577-96f5-443ccf8fa45f provider=TMONEY amount=5000 XOF"
  },
  {
    "occurredAt": "2026-12-07T15:25:44.399503Z",
    "action": "PROVIDER_INITIATED",
    "details": "reference=TM-5025b046-a3ea-4e01-af5d-418fd742bf70 tentative=1"
  },
  {
    "occurredAt": "2026-12-07T15:25:45.174578Z",
    "action": "PAYMENT_SUCCESS",
    "details": "via webhook TMONEY"
  },
  {
    "occurredAt": "2026-12-07T15:25:45.492456Z",
    "action": "MERCHANT_NOTIFIED",
    "details": "payment.succeeded evenement=0c1c7338-2e33-4cd3-8eb0-fe122ab923b8 tentative=1"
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
| `PAYMENT_EXPIRED` | Paiement passé en `FAILED` faute de validation par le client dans le délai |
| `PAYMENT_CANCELLED` | Paiement annulé par vous, passé en `FAILED` |
| `REFUND_REQUESTED` | Remboursement demandé (identifiant, montant, reste remboursable) |
| `REFUND_ATTEMPT_FAILED` | Échec temporaire d'une tentative de remboursement ; une nouvelle tentative est programmée |
| `REFUND_SUCCEEDED` | Remboursement accepté par l'opérateur |
| `REFUND_FAILED` | Remboursement refusé par l'opérateur, ou abandonné après 5 tentatives ; son montant redevient remboursable |
| `LATE_SUCCESS_AFTER_EXPIRY` | L'opérateur a confirmé le paiement après son expiration ; il reste `FAILED`, l'équipe Nexus Pay rembourse le client |
| `LATE_SUCCESS_AFTER_CANCELLATION` | L'opérateur a confirmé le paiement après votre annulation ; il reste `FAILED`, l'équipe Nexus Pay rembourse le client |
| `MERCHANT_NOTIFIED` | Notification de l'issue délivrée à votre URL |
| `MERCHANT_NOTIFICATION_FAILED` | Notification abandonnée après 8 tentatives ; le paiement reste valable |
| `WEBHOOK_CONFLICT` | L'opérateur a envoyé une notification contradictoire, ignorée : le statut affiché reste valable |

Le champ `details` est un texte destiné à un humain : son contenu peut changer. Appuyez votre code sur `action` uniquement.

---

## 10. Erreurs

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
| `MISSING_PARAMETER` | 400 | Paramètre `merchantReference` absent de la recherche | Ajouter le paramètre |
| `NOT_FOUND` | 404 | Paiement inexistant, ou d'un autre marchand | Vérifier l'identifiant et la clé d'API utilisée |
| `CONCURRENT_REQUEST` | 409 | Une requête avec la même clé est en cours ; ou, sur une annulation, le paiement change de statut au même instant | **Réessayer avec la même clé** après une courte attente (1 s) ; pour une annulation, relire le paiement puis réessayer s'il est encore `PENDING` |
| `INVALID_TRANSITION` | 409 | Annulation d'un paiement déjà `SUCCESS` ou `FAILED` (sans avoir été annulé) | Relire le paiement : son statut est définitif. **Ne pas réessayer.** |
| `IDEMPOTENCY_KEY_REUSED` | 422 | Même clé, corps différent | Erreur de votre côté : une clé a été réutilisée pour un autre paiement (ou un autre remboursement) |
| `REFUND_NOT_ALLOWED` | 409 | Remboursement d'un paiement qui n'est pas `SUCCESS` | Seul un paiement réussi se rembourse ; un paiement `PENDING` s'annule. **Ne pas réessayer.** |
| `REFUND_AMOUNT_EXCEEDED` | 422 | Montant supérieur à ce qui reste remboursable | `detail` donne le montant encore remboursable ; consulter la liste des remboursements du paiement |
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
| `GET /api/v1/payments?merchantReference=` suivi de 65 caractères | `merchantReference ne doit pas dépasser 64 caractères` |

---

## 11. Recommandations d'intégration

**Appelez l'API depuis votre serveur, jamais depuis le navigateur ou l'application du client.** La clé d'API donne accès à tous les paiements de votre compte : elle ne doit jamais quitter votre serveur.

**Enregistrez avant d'appeler.** Créez la commande chez vous avec sa clé d'idempotence, *puis* appelez l'API, *puis* enregistrez l'`id` reçu. Si votre serveur redémarre entre deux étapes, vous pourrez reprendre avec la même clé, ou retrouver le paiement par sa référence de commande ([§ 7](#retrouver-un-paiement-par-votre-référence-de-commande)).

**Réessayez avec la même clé**, jamais avec une nouvelle, tant que vous n'avez pas obtenu de réponse claire (`201`, `200` ou une erreur `4xx` autre que `409`). Espacez les tentatives : 1 s, 2 s, 4 s, 8 s…

**Ne faites confiance qu'aux notifications dont la signature est vérifiée** ([§ 8](#8-recevoir-les-notifications)). En cas de doute, confirmez par `GET /api/v1/payments/{id}`, qui fait foi.

**Ne considérez une commande comme payée qu'au statut `SUCCESS`.** Ni le `201`, ni la présence d'une `providerReference` ne prouvent que le client a payé.

**Vérifiez le montant** du paiement `SUCCESS` avant de livrer : comparez `amount` à celui de la commande.

**Prévoyez le cas `PENDING` prolongé** dans votre interface : un client peut ignorer la demande sur son téléphone, et le paiement n'expire qu'au bout de 30 minutes. Si vous lui proposez de relancer un **nouveau** paiement (nouvelle clé) avant cette échéance, **annulez d'abord l'ancien** ([§ 7](#annuler-un-paiement-en-attente)) : sans cela, les deux pourraient aboutir, et vous devriez rembourser l'un d'eux ([§ 7](#rembourser-un-paiement-réussi)). Si le client valide malgré tout l'ancienne demande déjà affichée sur son téléphone, ce paiement reste `FAILED` et l'équipe Nexus Pay rembourse le client.

**Gardez votre propre trace** : `id`, `Idempotency-Key`, `merchantReference` et statut final. Elle servira au rapprochement comptable.

---

## 12. Liste de contrôle avant la mise en production

- [ ] Chaque tentative de paiement a sa propre `Idempotency-Key`, enregistrée **avant** l'appel.
- [ ] Les erreurs réseau, les délais dépassés, les `5xx` et les `409` sont réessayés **avec la même clé**.
- [ ] Les erreurs `400` et `422` ne sont **pas** réessayées telles quelles.
- [ ] Le code s'appuie sur `code` et `status`, jamais sur le texte de `detail`.
- [ ] Les montants envoyés sont des entiers en F CFA.
- [ ] Le numéro est normalisé en `+228XXXXXXXX` et cohérent avec l'opérateur choisi.
- [ ] L'`id` de chaque paiement est conservé.
- [ ] La commande n'est livrée qu'au statut `SUCCESS`, après vérification du montant.
- [ ] Le cas d'un paiement qui reste `PENDING` jusqu'à 30 minutes, puis expire en `FAILED`, est prévu dans l'interface.
- [ ] Les notifications sont vérifiées : signature en temps constant, horodatage de moins de 5 minutes, corps lu en octets bruts.
- [ ] Les notifications en double (même `id`) sont ignorées, avec une réponse `2xx`.
- [ ] L'URL de notification répond en moins de 10 secondes, en `https`, sur une adresse publique.
- [ ] L'API n'est appelée que depuis votre serveur.
- [ ] La clé d'API est rangée dans un gestionnaire de secrets ou une variable d'environnement, absente du code source et de Git.
- [ ] Une réponse `401` déclenche une alerte chez vous, pas une boucle de nouvelles tentatives.

---

## 13. Tester en local

Prérequis : Docker et Java 21.

```bash
docker compose up -d postgres     # base de données
SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run   # API sur http://localhost:8080
```

Le profil `dev` autorise les secrets de développement des opérateurs, publics (sans lui, l'application refuse de démarrer), et les URL de notification en `http` vers votre poste. Il n'a sa place que sur votre poste.

Si le port 5432 est déjà pris sur votre machine : `NEXUSPAY_DB_PORT=5436 docker compose up -d postgres` (ou un autre port libre), puis lancez l'application avec en plus `DB_URL=jdbc:postgresql://localhost:5436/nexuspay`.

Créez ensuite un compte de test, qui vous donne une clé d'API :

```bash
./mvnw -q package -DskipTests
java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --creer-marchand="Ma boutique de test"
```

Pour recevoir les notifications sur l'un des récepteurs d'exemple du [§ 8](#8-recevoir-les-notifications), ajoutez son URL et le profil `dev` : `SPRING_PROFILES_ACTIVE=dev java -jar target/nexus-pay-0.1.0-SNAPSHOT.jar --creer-marchand="Ma boutique de test" --url-notification=http://127.0.0.1:8090/notifications`.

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

En local, les opérateurs sont **simulés** : la demande est « transmise » immédiatement, mais aucun client ne la validera, et le paiement reste `PENDING` jusqu'à son expiration, 30 minutes plus tard. Pour simuler la validation du client, envoyez la notification que l'opérateur enverrait, signée avec le secret de développement :

```bash
REF="TM-5025b046-a3ea-4e01-af5d-418fd742bf70"     # providerReference lue par GET
CORPS="{\"providerReference\": \"$REF\", \"status\": \"SUCCESS\"}"   # ou FAILED
SIGNATURE=$(printf '%s' "$CORPS" | openssl dgst -sha256 -hmac dev-tmoney-secret -hex | awk '{print $NF}')

curl -X POST http://localhost:8080/api/v1/webhooks/tmoney \
  -H "Content-Type: application/json" \
  -H "X-NexusPay-Signature: $SIGNATURE" \
  -d "$CORPS"
```

Pour Flooz : `/api/v1/webhooks/flooz` et le secret `dev-flooz-secret`.

Ces points d'entrée `/api/v1/webhooks/*` sont **réservés aux opérateurs** : en production, votre intégration ne doit jamais les appeler. Ils ne servent ici qu'à simuler le client.
