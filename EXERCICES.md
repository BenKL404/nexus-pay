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
| 7 | ~~Extensibilité~~ **fait** (annotations, réflexion, `ConstraintValidator`) | annotations, `ConstraintValidator`, `ServiceLoader`, réflexion | — |
| 8 | ~~Mesure~~ **fait** | JFR, JMH, allocation, thread-safety de `MessageDigest` | « métriques Prometheus » |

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

---

## Exercice 7 — annotations et réflexion : masquer les données personnelles — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur.

**Le problème.** Un record Java génère son `toString()`, et celui de `CreatePaymentRequest` affichait
`payerPhone=+22890123456`. Un simple `log.info("{}", requete)` aurait mis les numéros des clients dans
les journaux.

**La solution.** Une annotation `@Pii` posée sur le composant, un utilitaire `PiiMasking` qui la lit par
réflexion et masque la valeur (`payerPhone=**********56`), et un test qui parcourt tout le code pour
refuser un record sensible non protégé.

**Notions couvertes.**

- écrire une annotation : `@Retention(RUNTIME)` (sans quoi la réflexion ne la voit pas — un test le
  montre avec `CLASS`), `@Target(RECORD_COMPONENT)`, et la **propagation** des annotations d'un composant
  de record vers le champ, l'accesseur et le paramètre générés ;
- réflexion sur les records : `getRecordComponents()`, `RecordComponent.getAccessor()`, le constructeur
  canonique, `setAccessible` pour un record non public ;
- `ClassValue` : un cache par classe, calculé une fois, qui ne retient pas les classes déchargées ;
- scanner le classpath avec `ClassPathScanningCandidateComponentProvider` pour écrire un test
  d'architecture.

**Ce que les sabotages ont révélé** — deux fois, mes propres tests étaient faux :

| Sabotage | Résultat |
|---|---|
| `@Pii` retirée, rétention `CLASS`, masquage neutralisé, paquet de scan mal orthographié | détectés |
| `toString()` redéfini retiré | **non détecté** par la 1re version : pour un record, javac écrit réellement un `toString()` dans le `.class`, donc « le record déclare-t-il `toString` ? » répond toujours oui. Remplacé par un test de **comportement** (construire le record, regarder ce qui s'affiche) — maintenant détecté |
| — | la 2e version donnait un **faux positif** : la sentinelle était mise dans tous les champs texte, et `merchantReference` l'affichait légitimement. Corrigé : sentinelle dans les seuls champs `@Pii` |

Leçon : vérifier une *structure* (« la méthode existe ») est plus fragile que vérifier un
*comportement* (« la valeur n'apparaît pas »). Et un scan qui ne trouve rien valide tout : le test
`leScanTrouveBienLesRecords` est là pour que ça ne passe pas inaperçu.

### Suite : contrainte `@PhoneMatchesProvider`

Faite une fois les préfixes fournis (Yas : 70–73, 90–93 ; Moov : 78, 79, 96–99). Un numéro Moov ne peut
pas payer par T-Money : la requête est refusée en 400 au lieu d'être envoyée à l'opérateur pour rien.

**Notions couvertes.**

- contrainte **au niveau de la classe** (`@Target(TYPE)`), seule façon de comparer deux champs ;
- les trois attributs obligatoires d'une contrainte (`message`, `groups`, `payload`) ;
- `ConstraintValidatorContext` : désactiver le message par défaut et rattacher l'erreur au champ
  `payerPhone` avec `addPropertyNode` ;
- un validateur qui ne signale **que sa** faute, pour ne pas doubler les messages de `@Pattern` ;
- un enum à constructeur qui porte des données (`TMONEY("70", "71", …)`) ;
- valider sans Spring avec `Validation.buildDefaultValidatorFactory()` ;
- des tests dont les données viennent de la source externe, **pas** du code testé : remplacer `93` par
  `94` dans l'enum fait échouer précisément les cas `93` et `94`.

**Un bug ancien trouvé au passage.** Le test d'API attendait le message de la contrainte et a reçu
« Paramètre invalide. ». En vérifiant sur le code d'avant le chantier, toutes les erreurs de corps
(numéro mal formé, montant négatif…) donnaient ce même message, sans nommer le champ, depuis le premier
commit. Cause : une contrainte sur l'en-tête `Idempotency-Key` fait valider toute la méthode par Spring,
qui lève alors `HandlerMethodValidationException` ; le gestionnaire détaillé, celui de
`MethodArgumentNotValidException`, n'était jamais appelé. Le test existant ne vérifiait que le statut 400.

**Ce qui n'a pas été fait, et pourquoi.**

- **Portabilité des numéros** : sans objet. Au Togo, changer d'opérateur, c'est changer de numéro
  (précisé par l'utilisateur) ; le préfixe désigne donc toujours l'opérateur.
- **`ServiceLoader`** : les opérateurs sont déjà découverts par Spring (`List<PaymentProvider>`).
  Introduire `ServiceLoader` à côté ferait deux mécanismes de découverte pour une seule chose.

**À essayer toi-même** (vérifié). Dans
[WebhookNotification](src/main/java/tg/nexuspay/webhook/WebhookNotification.java), ajoute un troisième
composant `String payerPhone`. Puis lance `./mvnw test -Dtest=Exercice7PiiTest` après chaque étape :

1. sans rien d'autre : lis le message d'échec ;
2. fais ce qu'il demande, relance : le message **change**. Que dit-il, et pourquoi l'étape 1 ne
   suffisait-elle pas ?
3. corrige jusqu'à ce que ça passe, puis annule tes modifications.

Pourquoi ce record et pas `CreatePaymentRequest` : `WebhookNotification` n'est construit que par Jackson,
jamais par `new` dans le code. Ajouter un composant à `CreatePaymentRequest` changerait son constructeur,
et une dizaine de tests ne compileraient plus — tu verrais des erreurs de compilation, pas le garde-fou.
(C'était ma première proposition ; je l'ai vérifiée avant de te l'envoyer, et elle ne marchait pas.)

---

## Exercice 8 — mesurer — TERMINÉ

> Réalisé le 2026-12-01 à la demande de l'utilisateur.

Trois questions, trois mesures, et à chaque fois le résultat a décidé du code — y compris pour n'en
écrire aucun.

### Métriques Prometheus

Paiements créés, résultats de l'outbox, latence des opérateurs, arriéré et âge de la plus ancienne tâche,
sur `/actuator/prometheus`. Détail dans CLAUDE.md.

**Deux surprises en chemin :**

- **La configuration de production n'était chargée par aucun test**, depuis le premier commit. Le
  fichier de test s'appelait `application.yml` comme celui de production, et Spring ne charge que le
  premier trouvé sur le classpath. Mesuré par une sonde : `spring.application.name`, `nexuspay.outbox.lease`,
  l'exposition des métriques… tous `null` en test. Corrigé en renommant le fichier de test en
  `application.properties` (chargé *en plus*, et prioritaire). Tous les tests passent avec la vraie
  configuration chargée.
- Un compteur nommé `nexuspay.payments.created` est publié `nexuspay_payments_total` : Prometheus
  réserve le suffixe `_created`.

**Notions** : `MeterRegistry`, compteur / timer / jauge, `MeterBinder`, la référence **faible** que garde
une jauge, la cardinalité des étiquettes, `@AutoConfigureObservability`, la précédence
`.properties` / `.yml`.

### Threads virtuels épinglés ? Non (mesuré)

| Mesure | Résultat |
|---|---|
| Témoin : `sleep(50)` dans un `synchronized`, JFR seuil 20 ms | 1 événement — l'instrument fonctionne |
| Même témoin avec `-Djdk.tracePinnedThreads` | **rien affiché** : la sortie est perdue sous Surefire |
| Témoin `sleep(1)`, JFR seuil 0 ms | 1 événement — le seuil à 0 est bien appliqué |
| Nos tests concurrents, JFR seuil 0 ms | **100** threads virtuels démarrés, **0** épinglage |

Leçon : un zéro ne vaut que si l'instrument sait voir quelque chose. Sans les témoins, j'aurais conclu
deux fois à tort — d'abord sur un `grep` qui trouvait « pinned » dans le nom d'une option recopiée par
Surefire, puis avec un outil (`tracePinnedThreads`) dont la sortie n'arrivait nulle part.

### `MessageDigest` : partager ? Non. Mettre en cache ? Inutile (mesuré)

- **Partager une instance** : `Exercice8HachageTest` (20 000 empreintes en parallèle) **plante** à chaque
  passage avec un `MessageDigest` statique — `ArrayIndexOutOfBoundsException` dans le tampon interne.
  Pire que de mauvaises empreintes.
- **Coût d'une instance neuve**, mesuré avec JMH (`HashingBenchmark`) :

| | Instance neuve | Réutilisée |
|---|---|---|
| SHA-256 | 150 ns | 124 ns |
| HMAC-SHA256 | 832 ns | 268 ns |

  Moins d'une demi-microseconde par requête, quand une requête coûte des millisecondes. Décision : ne rien
  changer, et l'écrire dans la Javadoc de `Hashing`.

**Notions** : pourquoi JMH plutôt que `System.nanoTime()` en boucle (élimination du code mort,
préchauffage du JIT), `@State(Scope.Thread)`, renvoyer le résultat d'un benchmark ; lire un résultat en
le rapportant au coût total d'une requête.

**Ce qui n'a pas été fait** : le tableau de bord Grafana (rien ici pour vérifier qu'il s'affiche
correctement) ; une mesure d'épinglage avec le pilote PostgreSQL réel (pas de base PostgreSQL disponible
pendant ce chantier).

**À essayer toi-même** (vérifié). Dans `Hashing.sha256Hex`, remplace l'instance créée à chaque appel par
un `MessageDigest` `static final` partagé, puis lance `./mvnw test -Dtest=Exercice8HachageTest`. Le test
échoue — mais regarde le décompte : `Failures` ou `Errors` ? Que t'apprend la différence sur ce qui s'est
passé dans les threads ?

---

## Corrections après le parcours

> Faites le 2026-12-02 à la demande de l'utilisateur : les quatre limites signalées pendant les chantiers.

| Limite | Correction | Ce que la vérification a appris |
|---|---|---|
| Métriques lisibles par tous sur le port de l'API | Supervision sur un port séparé (8081) | La 1re version du test fixait elle-même ce port : elle serait restée verte si la production le perdait |
| Tests seulement sur H2 | Tests critiques rejoués sur PostgreSQL 16 (Testcontainers), par héritage | **Tous ignorés, build vert** : Testcontainers 1.21.3 est refusé par Docker 29. Corrigé en 1.21.4 ; un garde-fou vérifie qu'on tourne bien sur PostgreSQL |
| Webhook reçu avant la référence → 404, notification perdue | Mise de côté (`202`) puis réconciliation par balayage | Sur PostgreSQL, une violation de contrainte invalide toute la transaction : on lit avant d'insérer |
| Pas de tableau de bord | Prometheus + Grafana provisionnés dans `docker-compose` | Le panneau « taux d'échec » affichait « No data » **quand tout allait bien** ; corrigé, puis vérifié avec de vraies pannes |

**Notions nouvelles** : `management.server.port` et `@LocalManagementPort` ; Testcontainers,
`@ServiceConnection`, `@ImportTestcontainers` ; méthodes `@Test default` dans une interface ; inbox de
messages et réconciliation ; `rate()` et les séries absentes en PromQL (`or … * 0`) ; provisionnement Grafana.

**À essayer toi-même.** Lance la pile (`docker compose up -d`, voir README) et l'application, ouvre
`http://localhost:3000`, puis relance l'application avec `TMONEY_MODE=http` et
`TMONEY_BASE_URL=http://127.0.0.1:9` (un port où rien n'écoute). Crée quelques paiements T-Money et regarde,
panneau par panneau, comment une panne d'opérateur se voit : dans quel ordre les indicateurs réagissent-ils ?

