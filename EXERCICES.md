# Parcours Java avancé sur Nexus Pay

Le principe : chaque chantier est un vrai manque du code, pas un exercice inventé. Tu écris le code,
je relis. Les énoncés sont dans les fichiers `.java.todo` de
[src/test/java/tg/nexuspay/exercices/](src/test/java/tg/nexuspay/exercices/) : ils ne sont pas compilés
tant qu'ils portent cette extension.

```bash
# démarrer un exercice
cd src/test/java/tg/nexuspay/exercices
mv Exercice1ClockTest.java.todo Exercice1ClockTest.java
mv TestClock.java.todo TestClock.java
```

Le build échoue immédiatement : les tests décrivent une API qui n'existe pas encore. C'est voulu.
Tu as fini quand `./mvnw verify` est vert **sans que tu aies modifié les assertions**.

## Progression

| # | Chantier | Notions | Lien avec la feuille de route |
|---|---|---|---|
| 1 | ~~Horloge injectable~~ **fait** | `java.time`, `Clock`, classe abstraite, fabrique statique, immuabilité | prérequis de « expiration des paiements PENDING » |
| 2 | ~~Identité des entités~~ **fait** | contrat `equals`/`hashCode`, `instanceof` à motif, proxies Hibernate | — |
| 3 | ~~Erreurs typées~~ **fait** | `sealed interface`, `switch` à motifs, exhaustivité à la compilation | — |
| 4 | ~~Prouver l'idempotence~~ **fait** | `ExecutorService`, `CountDownLatch`, modèle mémoire Java | — |
| 5 | ~~Outbox + reprise~~ **fait** | `java.util.concurrent`, backoff, threads virtuels, `StructuredTaskScope` | « pattern outbox » |
| 6 | ~~Client HTTP réel~~ **fait** (format provisoire) | `java.net.http.HttpClient`, `CompletableFuture`, timeouts | « clients T-Money / Flooz » |
| 7 | Extensibilité | annotations, `ConstraintValidator`, `ServiceLoader`, réflexion | — |
| 8 | Mesure | JFR, JMH, allocation, thread-safety de `MessageDigest` | « métriques Prometheus » |

Tous les chantiers sont faisables : Temurin 21.0.13.1 LTS est installé dans
`~/.jdks/jdk-21.0.13.1+2`. Builder avec :

```bash
JAVA_HOME="$HOME/.jdks/jdk-21.0.13.1+2" ./mvnw verify
```

— ou, après avoir exporté `JAVA_HOME` dans ton `~/.bashrc`, simplement `./mvnw verify`.

La concurrence structurée (`StructuredTaskScope`, chantier 5) reste une API *preview* en Java 21 : elle
demande `--enable-preview` à la compilation et à l'exécution. On verra à ce moment-là ce que ça implique.

---

## Exercice 1 — rendre le temps injectable — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur, après qu'il a bloqué sur l'écriture de
> `TestClock`. L'énoncé ci-dessous est conservé ; le code est en place et les 18 tests passent.
> Un exemple commenté du même squelette sur un autre sujet reste disponible pour s'entraîner :
> `Thermometre.java` dans le répertoire temporaire de la session.

**Le problème.** `Instant.now()` est appelé en dur à cinq endroits
([Payment.java:76](src/main/java/tg/nexuspay/payment/Payment.java#L76), `:83`, `:98`,
[IdempotencyRecord.java:51](src/main/java/tg/nexuspay/idempotency/IdempotencyRecord.java#L51),
[AuditEvent.java:40](src/main/java/tg/nexuspay/audit/AuditEvent.java#L40)). Conséquence concrète : le jour
où tu voudras implémenter « un paiement resté `PENDING` plus de 15 minutes expire », tu ne pourras pas
l'écrire en test sans faire dormir le thread pendant un quart d'heure.

**Objectif.** Plus aucun `Instant.now()` dans `src/main`. Le temps est une dépendance comme une autre.

**Difficulté à affronter.** `Payment` est une entité JPA : Spring ne peut rien y injecter, puisque c'est
Hibernate qui l'instancie. Tu as donc deux options, et il faut choisir en connaissance de cause :
passer la `Clock` en paramètre des méthodes de domaine, ou introduire une fabrique de domaine qui, elle,
est un bean. Les tests fournis supposent la première. Dis-moi si tu penses que la seconde est meilleure —
l'argument existe.

**Étapes.**
1. `TestClock` (partie A du fichier) : étendre `Clock`. Lis son contrat avant d'écrire une ligne.
2. Faire passer `Clock` dans `Payment.create`, `attachProviderReference`, `complete`.
3. Même traitement pour `IdempotencyRecord` et `AuditEvent`.
4. Déclarer un bean `Clock` et l'injecter dans `PaymentService`, `WebhookService`, `AuditService`.
5. Mettre à jour les appelants existants (`PaymentTest`, `PaymentApiTest`) — le compilateur te les liste.

**Ce que je regarderai en relecture.** Si `withZone` respecte son contrat ; si tu as laissé une valeur
par défaut `Clock.systemUTC()` quelque part « au cas où » (c'est une erreur, et je t'expliquerai
pourquoi) ; quel bean tu as déclaré et dans quelle zone.

---

## Exercice 2 — `equals` et `hashCode` sur une entité JPA — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur. `Payment` et `IdempotencyRecord` comparent
> sur leur clé (id / clé d'idempotence) avec `instanceof` ; `AuditEvent` garde volontairement
> l'égalité par identité — la justification est dans sa Javadoc.

**Le problème.** Aucune des trois entités n'a `equals`/`hashCode`. Deux instances de la même ligne en
base sont donc considérées comme deux paiements différents.

**Objectif.** Faire passer `Exercice2IdentiteTest` pour `Payment`.

**Le vrai sujet.** Pas d'écrire les méthodes — ton IDE les génère en deux secondes, et sa version par
défaut (tous les champs) échoue à trois des tests. Le sujet est de comprendre pourquoi une entité
mutable avec identité technique a besoin d'un `equals` fondé sur l'id seul, et pourquoi
`AuditEvent`, dont l'id est `@GeneratedValue`, est un cas franchement plus difficile — au point qu'il
faut se demander s'il doit en avoir un du tout.

**Ce que je regarderai.** `instanceof` ou `getClass()`, et si tu sais défendre ton choix face aux proxies
Hibernate ; ce que tu as décidé pour `AuditEvent` et `IdempotencyRecord` ; si tu as pensé à
`record` comme alternative (et pourquoi c'est impossible pour une entité JPA).

---

## Exercice 3 — erreurs métier typées — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur.

**Le problème.** Six codes d'erreur écrits en `String` dans cinq fichiers, et un seul endroit leur
attribuant un statut HTTP : un `switch` sur chaînes avec `default -> 422`. Une faute de frappe
compilait et partait en 422 sans bruit. `PROVIDER_UNAVAILABLE` y tombait déjà, sans que personne ait
jamais choisi son statut.

**La solution.** [BusinessError](src/main/java/tg/nexuspay/common/BusinessError.java) : une
`sealed interface` et six records. Deux `switch` sans `default` la consomment ; le compilateur vérifie
qu'aucun cas n'est oublié.

**Notions couvertes**, toutes dans `BusinessError.message()` :

- `sealed` et la clause `permits` implicite quand les sous-types sont dans le même fichier ;
- `switch` sur un type, sans `default`, et la vérification d'exhaustivité ;
- record pattern : `case InvalidTransition(var from, var to)` teste le type et extrait les composantes ;
- garde `when`, et la règle de dominance : un cas général placé avant un cas gardé du même type est
  refusé (`this case label is dominated by a preceding case label`) ;
- `instanceof` avec record pattern, dans `Exercice3ErreursTest` ;
- `Class.getPermittedSubclasses()` / `isSealed()` / `isRecord()` : la réflexion sur les types scellés.

**À essayer toi-même** pour sentir la garantie : ajoute un record `PaymentExpired(UUID paymentId)`
dans `BusinessError`, compile, et suis les erreurs jusqu'à ce que ça passe. Tu devras toucher trois
fichiers : le compilateur t'en désigne deux (`BusinessError`, `ApiExceptionHandler`), puis
`./mvnw test` te désigne le troisième (la table de `Exercice3ErreursTest`).

---

## Exercice 4 — prouver l'idempotence sous concurrence — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur. Aucun code de production modifié.

**Le problème.** Le README affirmait que deux requêtes simultanées avec la même clé ne créent qu'un
paiement. Aucun test n'envoyait jamais deux requêtes en même temps.

**Ce que montrent les tests.**

| Situation | Résultat observé |
|---|---|
| 20 requêtes, même clé | `{201=1, 200=10, 409=9}`, 1 paiement, **1** appel opérateur — stable sur 8 passages |
| Idem, `saveAndFlush` remplacé par `save` | mêmes statuts, 1 paiement, mais **10** appels opérateur |
| 10 000 threads avancent une `TestClock` à champ simple | 3 à 621 secondes perdues, 5 échecs sur 5 |
| Idem avec `volatile` | toujours des secondes perdues, 5 échecs sur 5 |
| Idem avec `AtomicReference.updateAndGet` | 10 000 / 10 000, 5 succès sur 5 |

**Notions couvertes.**

- `Executors.newVirtualThreadPerTaskExecutor()` et le `try`-with-resources qui attend la fin des tâches ;
- `CountDownLatch` comme ligne de départ : sans elle, des tâches lancées en boucle ne sont pas
  simultanées et le test ne prouve rien ;
- `Future.get()`, qui relance dans le thread du test l'exception d'une tâche ;
- **visibilité contre atomicité** : `volatile` rend une écriture visible, il ne rend pas
  « lire-calculer-écrire » indivisible. `AtomicReference.updateAndGet` le fait, par
  compare-and-set en boucle ;
- choisir l'assertion qui détecte le vrai dommage : ici le nombre d'appels à l'opérateur, pas le
  nombre de lignes en base.

**À essayer toi-même.** Dans `Exercice4ConcurrenceTest`, retire les deux `CountDownLatch` (envoie
chaque requête dès que sa tâche démarre) et regarde la répartition des statuts dans la sortie : combien
de 409 reste-t-il ? Ce que ça dit de la fiabilité d'un test de concurrence sans ligne de départ.

---

## Exercice 5 — outbox et reprise automatique — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur. **Change le contrat de l'API** : la réponse `201`
> n'a plus de `providerReference`.

**Le problème.** L'opérateur était appelé dans la transaction de création. Une connexion à la base et
des verrous restaient tenus pendant un appel réseau, et un échec de l'opérateur faisait échouer la
création elle-même, sans reprise possible.

**La solution.** La création écrit le paiement **et** une tâche dans la même transaction. Un dispatcher
lit les tâches échues et appelle l'opérateur hors transaction, en parallèle sur threads virtuels.

**Notions couvertes.**

- frontières de transaction explicites avec `TransactionTemplate`, et le piège de l'auto-invocation
  qui rend `@Transactional` inopérant sur un appel via `this` ;
- compare-and-set **en base** : un `UPDATE ... WHERE` qui renvoie 0 ou 1, l'équivalent entre machines
  de l'`AtomicReference.compareAndSet` du chantier 4 ;
- bail (lease) et jeton de clôture (fencing token) ;
- backoff exponentiel plafonné, et le dépassement de `1L << n` ;
- `invokeAll` sur threads virtuels, et pourquoi `StructuredTaskScope` n'a pas été retenu (il annule les
  tâches sœurs en cas d'échec, ce qu'on ne veut pas ; et c'est une API en preview en Java 21) ;
- `InterruptedException` : rétablir le drapeau plutôt que l'avaler ;
- un `sealed interface` de résultats (`Outcome`), réutilisant le chantier 3 ;
- `@TestBean` pour substituer la `TestClock` du chantier 1 au bean `Clock`.

**Ce que les vérifications ont montré.**

| Sabotage | Détecté ? |
|---|---|
| Backoff constant | oui, deux tests |
| Jeton de clôture retiré de `complete` | **non** dans la 1re version des tests — réécrits, maintenant oui |
| Bail ignoré dans `claim` | **non** dans la 1re version des tests — test concurrent ajouté, maintenant oui |
| `@EnableScheduling` retiré | oui (`Exercice5PlanificationTest`) |
| `saveAndFlush` → `save` (le bug du chantier 4) | plus de double débit : l'outbox a supprimé la faille |

Leçon des deux « non » : un test peut passer pour une autre raison que celle qu'on croit. Ici, des
protections redondantes (statut `DONE`, filtre de `findDue`) masquaient l'absence de celle qu'on
voulait tester. Seul le sabotage le révèle.

**À essayer toi-même.** Dans `OutboxProperties`, mets `lease` à `PT0S` et relance
`Exercice5OutboxTest`. Lis quel test échoue et pourquoi : c'est la situation « l'appel opérateur dure
plus longtemps que le bail ».

---

## Exercice 6 — client HTTP vers l'opérateur — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur. **Le format des messages est provisoire** : la
> documentation T-Money / Flooz n'est pas disponible. Le client est générique, testé contre un faux
> opérateur, et désactivé par défaut (`mode: mock`).

**Ce qu'on croyait, ce qu'on a mesuré.** Avant d'écrire une ligne, trois expériences sur le JDK 21 du
projet (fichiers `Timeouts.java`, `Goutte.java`, `Annule.java` dans le répertoire temporaire) :

| Situation | `HttpRequest.timeout(500 ms / 1 s)` seul | Avec `get(délai)` + `cancel(true)` |
|---|---|---|
| Serveur muet 3 s avant les en-têtes | coupé à 511 ms | — |
| En-têtes, puis 3 s de silence dans le corps | coupé à 501 ms | — |
| Corps envoyé un octet toutes les 100 ms | **pas coupé : 4115 ms** | coupé à 1008 ms |
| Côté serveur, après abandon du client | — | sans `cancel` : 40 octets sur 40 envoyés ; avec : 11 |

D'où un délai global, et `CompletableFuture` employé pour une raison précise : borner tout l'échange et
pouvoir **annuler**. Une première version gardait *aussi* `HttpRequest.timeout` ; retiré après avoir
constaté que, à valeur égale, il ne servait à rien (tous les tests passent sans lui). Le reste du code reste synchrone : sur un thread virtuel, attendre
ne coûte presque rien, et une chaîne de `thenApply` n'apporterait que de la complexité.

**Notions couvertes.**

- `HttpClient` : un seul par opérateur, partagé ; `connectTimeout` ; `Redirect.NEVER` ;
- le délai global, l'annulation de l'échange réseau, et le timeout du JDK qui n'aurait pas suffi ;
- classer les erreurs en « réessayer » / « abandonner », avec une classe `sealed` ;
- l'ambiguïté d'un délai dépassé (l'opérateur a-t-il reçu la demande ?) et la clé d'idempotence qui
  la rend inoffensive ;
- ne pas laisser fuir de données personnelles dans les messages d'erreur ;
- `@ConditionalOnProperty` pour choisir une implémentation, `@DynamicPropertySource` pour un port connu
  seulement à l'exécution, `ApplicationContextRunner` pour tester qu'un contexte **refuse** de démarrer ;
- un serveur HTTP de test sans dépendance : `com.sun.net.httpserver`, livré avec le JDK.

**Sabotages** : annulation retirée, `send()` bloquant, corps recopié dans le message, refus traité comme
temporaire, écrasement silencieux dans `ProviderRegistry`, contrôle des délais retiré — les six sont
détectés. Un septième semblait ne pas l'être : il ne compilait pas, donc aucun test n'avait tourné.

**Deux erreurs de ma part pendant ce chantier**, utiles à connaître : j'ai d'abord supposé que
`HttpRequest.timeout` ne couvrait que l'attente des en-têtes (faux : il couvre le silence dans le corps
aussi, mais pas la durée totale) ; puis j'ai proposé ici une expérience dont j'annonçais le résultat sans
l'avoir lancée — lancée, elle donnait l'inverse. Elle est remplacée ci-dessous.

**À essayer toi-même.** Dans `HttpPaymentProvider.envoyer`, supprime la ligne `futur.cancel(true);` du
bloc `TimeoutException`, puis lance `./mvnw test -Dtest=Exercice6ClientHttpTest`. Un seul test échoue.
Lis son assertion qui casse : qu'est-ce qu'elle mesure, et pourquoi l'appel a-t-il pourtant bien été
coupé côté client ?
