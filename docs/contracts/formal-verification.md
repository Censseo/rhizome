# Vérification formelle des smart contracts — étude de faisabilité

> Étude, pas spécification : rien de ce qui suit n'est une règle de consensus. Les constats sur
> l'existant renvoient au code ; les mesures ont été prises sur ce dépôt (conteneur Linux x86-64,
> 4 cœurs, 15 Gio) et sont reproductibles avec [`lib-vm/verification/`](../../lib-vm/verification/README.md).
> **Statut** : étude + maquette exécutée — décisions à prendre en §10.

## Résumé

**C'est faisable, hors chaîne, sans toucher au consensus, et une première marche est déjà
franchie.** La maquette jointe prouve quatre propriétés du contrat `token.rs` *tel qu'il est
livré* — conservation de l'offre, émission réservée au déployeur et unique, débits autorisés,
refus de toute valeur native — pour tout appelant, toute entrée et tout état de stockage, en
24 preuves et 9 contrôles de non-vacuité (4 min 45 s sur 4 cœurs). Une variante où deux lignes sont interverties est refusée,
alors que **la suite de tests existante l'accepte** (§8.4).

Trois faits propres à ce dépôt rendent l'exercice plus simple qu'ailleurs :

1. **Le build est déjà reproductible au bit près.** Les 9 contrats recompilés ici avec le
   compilateur épinglé sont identiques octet pour octet aux binaires versionnés (§3.3). Le lien
   « cette source ↔ ce binaire » existe (`contracts.lock`) ; il manque seulement le troisième
   maillon « ↔ cette preuve ».
2. **Le sous-langage WASM accepté est minuscule.** `WasmModuleGuard` n'admet qu'une liste blanche
   d'opcodes entiers ; pas de flottants, pas de SIMD, pas de GC, 12 imports hôtes possibles. C'est
   la cible la plus favorable qui soit pour une vérification au niveau du binaire.
3. **Un modèle prouvé vaut pour toutes ses instances.** Les contrats n'ont pas de constructeur :
   les paramètres passent par un appel `init`, pas par le code. Tous les tokens déployés depuis le
   modèle ont donc *exactement* les mêmes octets, et un nœud peut reconnaître un contrat prouvé
   par simple comparaison de hash.

**Ce qu'il ne faut pas faire** : vérifier des preuves générales dans le consensus (approche B).
Aucun des outils étudiés ne produit de certificat vérifiable à coût borné ; l'étape est
irréversible (un vérificateur bogué devient une règle de consensus) et n'apporte rien que la
re-vérification hors chaîne par quiconque n'apporte déjà (§5).

**Le niveau de garantie atteignable** est une preuve *relative* à une base de confiance qu'il faut
nommer : le modèle de l'hôte, `rustc`/LLVM, l'interpréteur Chicory, le prouveur, et l'adéquation
de la spécification. La section 9 dit ce que chaque étape de la feuille de route en retire.

---

## 1. Ce que l'étude a examiné, et comment

Lecture du code de `lib-vm`, du chemin contrat de `lib-core` (`Executor`, `ContractProcessor`,
`TransactionAdmission`), des sources Rust des contrats et de leur outillage Gradle ; trois
expériences :

| Expérience | Résultat |
|---|---|
| Recompiler les 9 contrats avec la chaîne épinglée et comparer aux binaires versionnés | 9/9 identiques au bit près, 0,09–0,16 s par contrat |
| Prouver des invariants métier sur `token.rs` avec Kani 0.68.0 / CBMC 6.11.0 | 33 harnais vérifiés, 0 échec, 4 min 45 s (≈ 14 min de CPU) |
| Soumettre une variante boguée à la preuve **et** aux tests existants | preuve : refusée ; tests : acceptée |

Sur **Rattle** : le langage a été publié par Anthropic le 17 décembre 2026, en préversion de
recherche. Je n'en connais que la couverture de presse, pas le dépôt. D'après elle, c'est un
langage proche de Rust, à types dépendants, dont les preuves (assistant AnTT) descendent jusqu'au
code machine x86-64 d'un unique processus Linux ; Anthropic en déconseille l'usage en production.
Il ne cible pas WebAssembly et n'est donc pas utilisable pour nos contrats. Trois de ses idées se
transposent, et structurent cette étude : la preuve porte sur **l'artefact exécuté** et non sur la
source ; **le build échoue** quand une preuve manque ; **la base de confiance est énumérée**.

---

## 2. Vocabulaire : cinq mécanismes, cinq garanties

Ces mécanismes coexistent déjà partiellement dans le dépôt ; ils ne se remplacent pas.

| Mécanisme | Ce qu'il établit | Ici |
|---|---|---|
| Vérification de types | absence d'une classe d'erreurs, par construction | Rust (emprunts, types) ; validation WASM par Chicory |
| Analyse statique | propriété *décidable* du programme, sans l'exécuter | `WasmModuleGuard` : opcodes, imports, tailles |
| Tests | le comportement sur les cas **écrits** | ~150 tests dans `lib-vm`, pilotés à travers le consensus |
| Fuzzing | le comportement sur des cas **tirés** | absent du dépôt |
| Preuve formelle | une propriété pour **toutes** les entrées, relativement à un modèle | absent — objet de l'étude |

La colonne de droite du dernier rang est le seul vide. Les gardes à l'exécution
(`checked_add`, `fail()`) sont un sixième mécanisme : elles transforment une violation en trap,
elles ne prouvent pas qu'elle est impossible.

---

## 3. Cartographie de l'existant

### 3.1 Cœur Java

**Cycle de vie d'un contrat.** Deux transactions, `DEPLOY` (code 1) et `CALL` (code 2)
([TransactionKind](../../lib-core/src/main/java/rhizome/core/transaction/TransactionKind.java)).
Le champ `data` d'un `DEPLOY` est le binaire WASM brut, sans enveloppe ni métadonnées ; l'adresse
est `SHA-256(déployeur ‖ nonce)[:25]`. Il n'existe **ni mise à jour ni destruction** :
`deleteCode` ne sert qu'au journal d'annulation d'un reorg. Une adresse désigne donc un code
immuable — c'est ce qui rend possible de lier une preuve à un contrat déployé.

**Validation.** L'admission en mempool contrôle le gas et les frais, **pas le code**
([TransactionAdmission](../../lib-core/src/main/java/rhizome/core/mempool/TransactionAdmission.java)).
Le code est validé à l'exécution du bloc, dans
[`WasmContractProcessor.deploy`](../../lib-vm/src/main/java/rhizome/vm/WasmContractProcessor.java) :
un module refusé donne une transaction *revertie mais incluse*, qui paie son gas. Conséquence pour
la suite : toute règle ajoutée au déploiement est une règle de **validité d'état**, exécutée par
tous les nœuds sous le verrou unique du moteur.

**Frontière cœur ↔ VM.** `lib-core` ne dépend pas de Chicory : l'`Executor` appelle l'interface
[`ContractProcessor`](../../lib-core/src/main/java/rhizome/core/blockchain/ContractProcessor.java),
implémentée dans `lib-vm`. La VM ne touche jamais le grand livre : elle renvoie un `ContractResult`
(statut `OK` / `REVERTED` / `OUT_OF_GAS`, gas consommé, transferts natifs *demandés*) que
l'exécuteur applique.

**Stockage.** Code et stockage sont deux domaines de l'arbre de Merkle creux d'état
(`CONTRACT_CODE` 0x05, `CONTRACT_STORAGE` 0x06) : la racine d'état d'un en-tête engage donc le
code de chaque contrat, et `GET /state/proof` en fournit une preuve d'inclusion à un client léger.
Le déployeur est écrit par l'hôte sous la clé vide, que `storage_write` interdit au contrat.

**Erreurs.** Trois issues, traitées différemment et délibérément : un *revert* ou un *out-of-gas*
est un verdict déterministe (gas payé, écritures abandonnées) ; une `Error` JVM (`OutOfMemoryError`,
défaut de lecture du store, `HostFault`) **n'est jamais** convertie en verdict — elle remonte et
arrête le nœud, « un crash vaut mieux qu'un fork ».

**Ressources.** Gas par instruction et par appel hôte ; plafonds `maxTxGas` 50 M et `maxBlockGas`
250 M vérifiés avant toute exécution ; charge utile d'une transaction ≤ 128 Kio
(`TransactionDto.MAX_DATA`), bloc ≤ 4 Mio. Un écart à noter : `WasmVm.MAX_CODE_SIZE` vaut
256 Kio, mais le plafond de 128 Kio de la transaction est atteint le premier.

**Appels entre contrats et permissions.** `call_contract` ; profondeur ≤ 8 ; **réentrance refusée**
(un contrat déjà sur la pile renvoie un échec) ; chaque trame s'exécute sur une surcouche du store,
fusionnée dans le parent seulement en cas de succès ; gas partagé. Il n'y a pas de système de
permissions au niveau du protocole : l'appelant, le contrat courant, la valeur et le déployeur sont
fournis par l'hôte et infalsifiables, et chaque contrat fait ses propres contrôles.

### 3.2 Runtime WASM

| Point | Constat |
|---|---|
| Moteur | Chicory **1.7.5**, interpréteur pur Java, épinglé (`lib-vm/build.gradle`) ; pas de compilation AOT, pas de JNI |
| Sous-ensemble accepté | liste **blanche** d'opcodes : MVP entier, extension de signe, mémoire en bloc, tables et références de fonction. Refusés : flottants (y compris conversions), SIMD, GC, exceptions, appels terminaux, atomiques |
| Mémoire | mémoire linéaire ≤ 1024 pages (64 Mio) par instance **et** par arbre d'appels ; pile d'opérandes ≤ 2²⁰ ; profondeur d'appel WASM ≤ 1024 ; tables ≤ 65 536 entrées |
| Imports | uniquement des fonctions du module `env`, parmi 12 noms (`WasmVm.AbiFn`) ; tout autre import fait refuser le module |
| Exports | `call` obligatoire ; la section `start` n'est pas exécutée |
| Accès à l'hôte | aucun hors ABI : pas de WASI, pas d'horloge, pas d'aléa, pas de réseau |
| Sections custom | acceptées et conservées (bornées par `WasmPreScan`) — point utile au §5.3 |

**Déterminisme.** Assuré par construction plutôt que par convention : exécution entière seulement ;
tous les budgets sont des constantes réseau réservées *avant* allocation, donc indépendantes de
`-Xmx`/`-Xss` ; l'exécution tourne sur un thread à pile fixe de 64 Mio ; le coût d'analyse du
module est facturé à chaque appel, cache chaud ou froid, pour que `gasUsed` ne dépende pas d'un
état local.

**Différences entre plateformes.** Le même bytecode Java interprète le même WASM partout ; il n'y
a pas de génération de code natif par contrat. Deux réserves, toutes deux hors du périmètre de
cette étude mais à garder en tête : le nœud a deux formes d'exécution (JVM avec JIT, binaire
GraalVM natif), dont l'équivalence repose sur la sémantique Java ; et Chicory n'est pas
formellement vérifié — sa conformité repose sur la suite de tests de la spécification.

### 3.3 Chaîne Rust → WASM

| Point | Constat |
|---|---|
| Compilateur | `rustc` **1.94.1**, épinglé par `lib-vm/contracts/rust-toolchain.toml` et inscrit dans la section `producers` de chaque binaire |
| Cible | `wasm32-unknown-unknown`, `--crate-type=cdylib` |
| Invocation | `rustc` direct, **sans Cargo**, depuis `contracts/` : `-C opt-level=3 -C strip=debuginfo` |
| wasm-bindgen / WASI / wasm-pack | aucun |
| Dépendances | **aucune** : `#![no_std]`, un fichier par contrat, seule la bibliothèque `core` |
| Optimisation | LLVM `opt-level=3` ; pas de `wasm-opt` ; pas de `overflow-checks` (le dépassement arithmétique **s'enroule en silence** dans le binaire livré) |
| `unsafe` | 2 à 18 occurrences par contrat, toutes à la frontière hôte : appels des imports `extern "C"` et trap `core::arch::wasm32::unreachable()` |
| Reproductibilité | **vérifiée** : 9/9 binaires identiques au bit près |
| Gouvernance | `contracts.lock` (sha256 de chaque paire `.rs`/`.wasm`), contrôlé à chaque `check` sans toolchain Rust ; `compileContracts` en option |

La reproductibilité a trois conditions, documentées dans `contracts/README.md` et confirmées ici :
`rustc` direct, répertoire courant `contracts/` (le chemin du fichier est embarqué dans les
messages de panique), `strip=debuginfo`. Elle n'a été vérifiée que sous Linux x86-64.

**La chaîne permet-elle d'introduire des annotations ?** Oui, à deux conditions qui tiennent à sa
forme actuelle :

- Le source ne compile pas hors `wasm32` (`core::arch::wasm32`, `#![no_main]`, gestionnaire de
  panique). Un prouveur, qui compile pour l'hôte, ne peut donc pas le lire tel quel. Expérience
  faite : garder ces trois éléments derrière `#[cfg(not(kani))]` produit un `token.wasm`
  **identique au bit près** — le contrat peut devenir vérifiable sur place sans changer un octet
  de ce qui est déployé.
- Tout outil exigeant une bibliothèque de spécification (`vstd` pour Verus, `creusot-contracts`)
  impose Cargo et sa propre version de compilateur. Cela rompt l'invocation épinglée : les octets
  bougeraient, une fois, pour tous les contrats concernés.

Observation annexe, sans rapport avec la preuve : `token.wasm` porte ~436 octets de sections
`name`, `producers` et `target_features` sur 2 918. Au tarif d'analyse de 32 gas/octet facturé à
**chaque appel**, c'est ~14 000 gas par appel, pour des octets que l'exécution n'utilise pas.
`producers` sert à vérifier l'épinglage ; les deux autres non.

### 3.4 Garanties déjà acquises

| Garantie | Mécanisme | Nature |
|---|---|---|
| Bac à sable (aucune E/S hors ABI) | liste blanche d'imports | analyse statique, au déploiement |
| Déterminisme | liste blanche d'opcodes, budgets constants, pile fixe | analyse statique + conception |
| Terminaison | gas par instruction | garde à l'exécution |
| Atomicité, annulation exacte au reorg | surcouches par trame, journaux d'annulation | conception + tests |
| Pas de réentrance | pile d'appels contrôlée par l'hôte | garde à l'exécution |
| Identité (appelant, déployeur) infalsifiable | fournie par l'hôte | conception |
| Source ↔ binaire des modèles | `contracts.lock` | hash, à chaque build |
| Correction métier des modèles | tests, 11 passes d'audit, arithmétique `checked_*` | tests + revue |

Tout ce qui précède la dernière ligne protège **le nœud contre le contrat**. Seule la dernière
protège **l'utilisateur du contrat**, et c'est la seule qui ne repose sur aucune démonstration.

---

## 4. Outils de vérification

### 4.1 Vérification statique avant compilation

Ce que la chaîne donne déjà ou peut donner à coût quasi nul :

- **Non-déterminisme** : déjà traité, et au bon endroit — sur le binaire, au déploiement. Une
  analyse côté source serait redondante et plus faible.
- **Dépendances dangereuses** : sans objet aujourd'hui (aucune dépendance). À surveiller le jour
  où Cargo entre dans la chaîne.
- **Accès mémoire** : le Rust sûr les garantit ; les blocs `unsafe` sont les appels hôtes, dont la
  validité (pointeurs, longueurs) est précisément ce qu'un prouveur comme Kani contrôle.
- **Capacités** : la liste d'imports d'un module est une sur-approximation *exacte et gratuite* de
  ce qu'il peut faire. Un contrat qui n'importe pas `transfer_value` ne peut pas sortir de coin
  natif ; sans `call_contract`, il n'appelle personne ; sans `storage_write`, il est pur. Ce sont
  de vraies garanties, prouvées par inspection du binaire, que le nœud calcule déjà sans les
  exposer (§5.4).

### 4.2 Propriétés métier — comparaison

Critères propres à notre pile : contrats `no_std` mono-fichier ; `unsafe` à la frontière hôte ;
compilateur épinglé ; besoin d'un résultat re-vérifiable par un tiers.

| Outil | Principe | `unsafe` / FFI | Impact sur la chaîne | Résultat produit | Verdict pour nous |
|---|---|---|---|---|---|
| **Kani** | model checking borné (CBMC → SAT) sur le MIR, exact au bit | **oui**, nativement | nul : harnais à côté du source | verdict, contre-exemple ; pas de certificat | **premier choix** — exécuté, §8 |
| **Verus** | déductif, SMT (Z3) ; spécifications et preuves dans le code | via jetons de permission, pas le FFI brut | fort : macro `verus!`, `vstd`, Cargo, toolchain propre | verdict ; pas de certificat | second temps, pour ce qui dépasse Kani |
| **Creusot** | déductif, vers Why3 puis prouveurs SMT | non (`#[trusted]`) | fort : nightly épinglé, `creusot-contracts` | sessions Why3 rejouables | alternative à Verus ; écosystème plus étroit |
| **Prusti** | déductif, vers Viper | non | fort : vieux nightly | verdict | à écarter : développement ralenti |
| **Aeneas** | traduction du Rust *sûr* vers Lean 4 / F* / Rocq, preuve interactive | **non** | fort : il faut isoler un cœur pur sans `unsafe` | **terme de preuve** vérifié par un noyau | seul chemin vers un vrai certificat ; coût humain élevé |
| Why3, Z3 | infrastructure | — | — | — | moteurs des précédents, pas des points d'entrée |
| Lean / Rocq | assistants de preuve | — | — | certificat | via Aeneas, ou pour une sémantique WASM mécanisée |

Précisions qui comptent pour le choix :

- **Kani n'est pas « du test amélioré »**. Quand toutes les boucles sont déroulées jusqu'au bout —
  ce que l'outil vérifie par des assertions de déroulement — le résultat couvre *toutes* les
  valeurs des entrées symboliques. `token.rs` n'a que des boucles à bornes constantes (25, 8) :
  la condition est remplie. Elle ne l'est pas partout : `pair.rs` calcule une racine carrée
  entière par itération de Newton sur 128 bits (`isqrt_u128`), boucle sans borne constante qui
  exige un contrat de boucle ou un outil déductif.
- **Kani compile avec son propre `rustc`** (un nightly d'août 2026 pour la 0.68.0), pas avec le
  1.94.1 qui produit le binaire. La sémantique de Rust est la même ; le compilateur ne l'est pas.
- **Aucun de ces outils ne lit le WASM.** Tous prouvent le source.
- Les **appels entre contrats** sont le vrai mur. `pair.rs`, `launchpad.rs` et `agent_wallet.rs`
  dépendent du comportement du contrat appelé. La preuve doit alors soit supposer une
  spécification du callee (et la prouver séparément sur lui), soit modéliser n'importe quel
  callee. La réentrance refusée par l'hôte simplifie beaucoup ce raisonnement — c'est un atout
  réel de l'architecture actuelle.

Types de propriétés et outil suffisant :

| Propriété | Exemple dans le dépôt | Suffisant |
|---|---|---|
| Précondition / postcondition d'un appel | `transfer` débite l'appelant d'exactement `amt` | Kani |
| Invariant de stockage | l'offre totale est constante après `init` | Kani (invariant inductif sur un appel) |
| Assertion ponctuelle, absence de panique | aucun accès hors bornes, aucun dépassement | Kani, par défaut |
| Conservation d'actifs | `x·y ≥ k` après un swap (`amm.rs`) | Kani si l'arithmétique 128 bits reste traitable ; sinon Verus |
| Plafond d'émission | seul `init` crée des unités, une fois | Kani |
| Permissions | débit ⇒ propriétaire ou allocation suffisante | Kani |
| Propriété sur une suite non bornée d'appels | — | invariant inductif (tous outils) |
| Propriété de vivacité, équité économique | « le vendeur finit par être payé » | hors de portée de tous |

### 4.3 Du source au binaire — le point essentiel

Une preuve sur `token.rs` dit quelque chose de `token.wasm` seulement si le compilateur a préservé
la sémantique. Quatre façons de fermer cet écart, par force croissante :

| Voie | Ce qu'elle garantit | Ce qui reste à croire | Faisabilité ici |
|---|---|---|---|
| **A. Build reproductible + hash** | le binaire déployé *est* celui que le compilateur épinglé tire de la source prouvée | `rustc` et LLVM corrects sur ce programme | **acquis** : `contracts.lock`, 9/9 |
| **B. Test différentiel** | le binaire et le modèle prouvé s'accordent sur des entrées tirées | idem, moins les erreurs que les tirages trouvent | simple : la VM de test existe (`MapHostState`) ; ce n'est **pas** une preuve |
| **C. Preuve sur le binaire** | la propriété vaut pour les octets exécutés | une sémantique formelle du WASM, le modèle de l'hôte | à instruire — voir ci-dessous |
| **D. Compilateur vérifié** | préservation sémantique prouvée | — | **inexistant** pour Rust → WASM |

La voie **A** est celle de la maquette. Elle lie cryptographiquement la preuve à un hash de
binaire, ce qui répond à la question posée, mais il faut être exact sur sa portée : elle prouve
l'*identité* du binaire, pas sa *correction*. Un bug de LLVM en `opt-level=3` produirait un binaire
reproductible, lié à une preuve valide, et faux. Le risque est faible sur des programmes entiers
de quelques kilo-octets ; il n'est pas nul et aucun artefact ne le mesure.

La voie **C** supprime le compilateur de la base de confiance, et notre VM y est
exceptionnellement adaptée : sous-ensemble entier, pas de flottants, ABI de 12 fonctions, binaires
de 0,6 à 7,7 Ko. Des précédents existent sur une plateforme voisine (contrats Soroban, eux aussi
Rust → WASM) : le prouveur Sunbeam de Certora opère au niveau du bytecode WASM. Je n'ai pas
vérifié sa licence ni s'il accepte un hôte autre que Soroban ; c'est la première question de
l'étape 4 de la feuille de route. Deux limites demeurent quelle que soit l'issue : la preuve vaut
pour la *spécification* du WASM alors que l'exécution est celle de Chicory, et le modèle de l'hôte
(les 12 fonctions de `WasmVm.hostFunctions`) reste une transcription manuelle du Java.

**Ce que vaut une approche limitée au source** : elle détecte les erreurs de logique — qui sont,
dans l'historique d'audit du dépôt, la totalité des défauts de contrats recensés (init devançable,
transfert silencieux, produits bloqués). Elle ne dit rien d'une miscompilation ni d'un écart entre
la sémantique supposée de l'hôte et son code.

---

## 5. Architecture cible

### 5.1 Les trois artefacts

| Artefact | Contenu | Existe aujourd'hui |
|---|---|---|
| Binaire | `token.wasm` | oui |
| Spécification | les propriétés, exécutables et lisibles (`harness.rs`) ; le modèle de l'hôte | maquette |
| Preuve | ce qui permet à un tiers de se convaincre | voir ci-dessous |

Pour les outils à solveur (Kani, Verus, Creusot), **il n'y a pas d'objet « preuve »** : le résultat
est un verdict. Ce qui en tient lieu est la *recette rejouable* — source, spécification, versions
d'outils, toutes désignées par hash — et la garantie tient à ce que n'importe qui peut la rejouer.
Seule la filière Aeneas/Lean produit un certificat au sens strict. L'architecture ne doit donc pas
supposer qu'un fichier de preuve existe.

### 5.2 Chaîne de production

Les neuf étapes du brief se projettent ainsi sur le dépôt ; les quatre premières colonnes sont
dans la maquette.

| # | Étape | Réalisation | État |
|---|---|---|---|
| 1 | Développement Rust | `contracts/*.rs` | existant |
| 2 | Propriétés et invariants | `verification/<contrat>/harness.rs` | maquette |
| 3 | Compilation WASM | `compileContracts` | existant |
| 4–5 | Obligations et preuves | Kani | maquette |
| 6 | Vérification indépendante | rejouer `verify.sh` ; à terme un second outil | maquette (un seul outil) |
| 7 | Liaison cryptographique | `token.proof.lock`, chaîné à `contracts.lock` | maquette |
| 8 | Déploiement | `DEPLOY` inchangé | existant |
| 9 | Validation au déploiement | comparaison de hash, hors consensus | à faire (§5.4) |

### 5.3 Approche A (hors chaîne) contre approche B (sur chaîne)

| | A — hors chaîne | B — sur chaîne |
|---|---|---|
| Ce que fait le nœud | rien, ou compare un hash | vérifie la preuve à l'exécution du `DEPLOY` |
| Sécurité | la garantie vaut pour qui rejoue ou fait confiance à qui a rejoué | garantie uniforme, appliquée par le protocole |
| Risque de consensus | **nul** | élevé : le vérificateur devient une règle de consensus |
| Coût par déploiement | nul | temps de vérification sous le verrou du moteur, à faire payer en gas |
| Taille | preuves hors chaîne ; 32 octets si on publie un hash | plafonnée à 128 Kio par transaction |
| Complexité | un script et une tâche Gradle | un vérificateur de preuves en Java, métré, déterministe, à maintenir pour toujours |
| Réversibilité | totale | aucune sans hard fork |

L'approche B se heurte à trois obstacles concrets, pas à une préférence :

1. **Il n'y a rien à vérifier.** Kani, Verus et Creusot ne produisent pas de certificat. Re-jouer
   la preuve sur chaîne voudrait dire embarquer un solveur SAT/SMT dans le consensus : temps de
   calcul non borné, résultat sensible à la version et aux heuristiques. C'est exactement le
   non-déterminisme que `lib-vm` s'emploie à exclure.
2. **Un certificat Lean se vérifie, mais pas à bas coût.** Il faudrait réimplémenter un noyau de
   vérification en Java, le métrer en gas, et accepter des termes de preuve qui se comptent
   couramment en méga-octets face à un plafond de 128 Kio.
3. **L'attestation succincte (zk) déplace le problème.** Prouver « le vérificateur V a accepté »
   dans une zkVM donne un objet court, mais introduit une cryptographie nouvelle dans le consensus
   et un coût de génération considérable. C'est un sujet de recherche, pas une étape.

Ce que B apporterait — que personne ne puisse déployer un contrat non prouvé — n'est par ailleurs
pas souhaitable sur une chaîne ouverte : cela interdirait tout contrat qui n'a pas de
spécification. La valeur est dans l'**étiquette vérifiable**, pas dans l'interdiction.

**Recommandation : A, avec un ancrage sur chaîne qui n'est pas une vérification.**

### 5.4 Ancrage sans changement de consensus

Trois niveaux, chacun utilisable seul, aucun ne modifiant la validité d'un bloc :

1. **Dans le dépôt** — `*.proof.lock` à côté de `contracts.lock`, et une tâche Gradle
   `verifyContractProofs` qui, comme `verifyContractFixtures`, ne fait que comparer des hash et
   n'exige aucun prouveur. Modifier un contrat prouvé sans rejouer sa preuve casse le build.
2. **Dans le nœud** — `GET /contract` renvoie le sha256 du code et l'ensemble de capacités tiré
   des imports ; le tableau de bord affiche « identique au modèle `token`, propriétés P1–P4
   prouvées » quand le hash correspond à une entrée livrée avec le nœud
   (`dashboard/templates/manifest.json` est déjà cette liste éditoriale). Lecture seule.
3. **Sur la chaîne** — une attestation publiée dans une **data box** : registres `HASH32` pour le
   code, la spécification et la recette, `STRING` pour les versions d'outils, signée par son
   propriétaire. Les boîtes existent, sont engagées dans la racine d'état et prouvables à un
   client léger. La chaîne ne juge pas l'attestation ; elle la rend introuvable à falsifier et
   attribuable. Chaque portefeuille choisit les attestateurs qu'il croit — ou rejoue.

Une alternative a été écartée : inscrire le hash de la spécification dans une section custom du
module. Le binaire s'auto-décrirait, mais chaque octet de module est facturé à chaque appel
(+1 344 gas par appel pour 42 octets), et la preuve d'un binaire ne peut pas contenir le hash
d'un artefact qui dépend de ce binaire.

Une quatrième marche **toucherait** le consensus et n'est mentionnée que pour la borner : des
contrôles *décidables* supplémentaires au déploiement (par exemple un mode « sans `call_contract` »
déclaré et vérifié). Ce serait une extension de `WasmModuleGuard`, derrière une hauteur
d'activation comme `boxActivationHeight`. Ce n'est pas de la vérification de preuve.

---

## 6. Déterminisme et consensus

| Exigence du brief | Avec l'approche A |
|---|---|
| Tous les validateurs exécutent le même programme | inchangé : le code est engagé dans la racine d'état |
| La vérification donne un résultat déterministe | sans objet pour le consensus : elle n'y participe pas |
| Pas de dépendance à l'heure, au réseau, à une source externe | idem ; l'outillage de preuve ne tourne sur aucun nœud |
| Indépendance de l'architecture matérielle | idem |
| Erreurs traitées identiquement | idem ; un prouveur qui échoue casse un build, pas un bloc |

**La vérification est entièrement dissociée de l'exécution**, et c'est la propriété à préserver.
Le binaire prouvé est le binaire exécuté, sans instrumentation : la maquette n'a modifié aucun
fichier existant, `contracts.lock` est inchangé, donc le gas, la racine d'état et les blocs le sont
aussi.

Un seul piège mérite d'être nommé : la tentation, une fois une propriété prouvée, de retirer la
garde d'exécution correspondante pour économiser du gas (le `checked_add` de `do_transfer`). La
preuve vaut sous un modèle ; la garde vaut sans condition. Les garder toutes les deux coûte
quelques instructions.

---

## 7. Performances et coûts

Mesuré sur la maquette :

| Poste | Aujourd'hui | Avec preuve (approche A) |
|---|---|---|
| Compilation d'un contrat | 0,09–0,16 s | inchangé |
| Génération + vérification de preuve (`token`, 33 harnais) | — | 4 min 45 s sur 4 cœurs, ≈ 14 min de CPU |
| Contrôle de cohérence au build (`--check`) | — | < 0,1 s, sans prouveur |
| Taille du binaire déployé | 2 918 octets | **inchangée** |
| Gas de déploiement (`500 + 256/octet`) | 747 508 | **inchangé** |
| Gas par appel | — | **inchangé** |
| Temps de validation d'un bloc | — | **inchangé** |
| Stockage sur chaîne | — | 0 ; une boîte d'attestation si niveau 3 du §5.4 |
| Charge des validateurs | — | **nulle** |

Tout le coût est du côté de l'auteur du contrat, hors ligne. C'est la conséquence directe de
l'approche A, et son principal argument.

Le temps de preuve ne s'extrapole pas linéairement : il dépend de la largeur des entrées
symboliques et de l'arithmétique. `amm.rs` et `pair.rs` multiplient des entiers de 128 bits, ce
que les solveurs SAT supportent mal ; il faut s'attendre à des temps d'un autre ordre, ou à
devoir passer à un outil déductif. C'est la principale inconnue chiffrée de l'étude.

**Banc d'essai proposé** pour l'étape 2, par contrat : temps de preuve à froid, mémoire de pointe
du solveur, nombre de propriétés, et — pour toute modification de source rendue nécessaire — delta
d'octets et de gas par sélecteur mesuré avec `GasCostBenchmark`, qui existe déjà. Un contrat dont
la preuve dépasse un budget fixé (par exemple 15 min) est une information sur l'outil, pas un
échec.

Pour mémoire, l'approche B ajouterait à chaque `DEPLOY` un temps de vérification exécuté par tous
les nœuds sous le verrou du moteur, à l'intérieur d'un intervalle de bloc de 5 s.

---

## 8. Maquette

Dans [`lib-vm/verification/token/`](../../lib-vm/verification/README.md). Elle ne modifie aucun
fichier existant et n'est branchée sur aucune tâche Gradle.

### 8.1 Choix du contrat

`token.rs` : modifications d'état, transferts de valeur (les soldes), permissions (init réservé au
déployeur, allocations), cinq chemins d'exécution et un chemin par défaut. Il est aussi la brique
dont dépendent `pair`, `launchpad` et `agent_wallet` : leurs preuves supposeront la sienne.
`launchpad.rs` (valeur native, appels sortants) est le bon second contrat ; il n'est pas traité.

### 8.2 Ce qui est prouvé

Pour **un appel quelconque** — tout appelant, tout déployeur, toute valeur attachée, toute entrée
de toute longueur, tout état de stockage préalable de toute taille :

| | Propriété | Type |
|---|---|---|
| P1 | une fois initialisé, aucun appel ne change la somme des soldes | invariant, conservation |
| P2 | avant initialisation l'offre est nulle ; seul `init` appelé par le déployeur la crée, du montant demandé, à son profit, et ferme l'initialisation | plafond d'émission, permission |
| P3 | un solde ne baisse que pour son titulaire, ou pour un dépensier dont l'allocation baisse d'exactement ce montant ; une allocation ne change que par son titulaire ou son dépensier | permission |
| P4 | un appel portant de la valeur native n'aboutit jamais | sûreté des fonds |
| — | aucune panique, aucun accès hors bornes, aucun dépassement arithmétique, sur aucun chemin | assertions implicites |
| — | le contrat n'adresse que trois formes de clé et touche au plus trois clés par appel | disposition du stockage |

Chaque propriété est établie pour un appel ; les hypothèses sur l'état initial (valeurs bien
formées, soldes nuls avant `init`) sont rétablies par toute écriture, ce que le modèle vérifie.
Elles tiennent donc par récurrence sur toute suite d'appels. L'argument est complet parce que
`token.wasm` n'importe pas `call_contract` : aucun code étranger ne s'exécute au milieu d'un appel.

Le stockage est modélisé **paresseusement** : une cellule apparaît, avec une valeur initiale
arbitraire, à la première lecture de sa clé. La preuve ne borne donc pas le nombre de comptes.
Un harnais de non-vacuité contrôle que l'élagage des chemins qui trappent n'a pas vidé les preuves
de leur sens : un transfert, une dépense d'allocation et une émission réels restent atteignables.

### 8.3 Ce qui est supposé

- **Le modèle de l'hôte** (la première moitié de `harness.rs`) : `storage_read`/`storage_write` sont une
  table associative ; un trap annule les écritures de la trame ; appelant, déployeur et valeur
  viennent de l'hôte. Chaque point correspond à du code Java lu, pas prouvé.
- **Des substitutions textuelles** entre `token.rs` et ce que lit le prouveur : quatre lignes
  retirées (attributs de crate, gestionnaire de panique), neuf modifiées (le trap, la visibilité
  des huit imports). Le script refuse un source qu'elles ne décrivent plus ; le §3.3 montre
  comment les ramener à zéro.
- **Kani, CBMC et CaDiCaL** sont corrects ; **`rustc` 1.94.1 et LLVM** compilent fidèlement.

### 8.4 Le contrat volontairement faux

`buggy/self_transfer.patch` intervertit deux lignes de `do_transfer` : le solde du destinataire
est lu avant l'écriture de celui de l'émetteur. Sur un transfert à soi-même, le solde est d'abord
débité puis réécrit à l'ancienne valeur augmentée du montant — chacun peut créer des unités.

| | Contrat livré | Variante boguée |
|---|---|---|
| Preuve (`verify.sh`) | 33/33 | **refusée** : P1 échoue sur `transfer` et `transfer_from` (31/33) |
| Tests existants (`TokenContractTest`, `TokenPairTest`, `LaunchpadContractTest`, `AgentWalletTest`, `CrossContractTest`, `ContractConsensusTest`, `WasmAdversarialTest`) | passent | **passent aussi** — 71 tests, 7 classes, 0 échec |

C'est l'illustration la plus directe de la différence entre tests et preuve : aucun test ne
détecte le transfert à soi-même, et le solveur trouve ce cas sans qu'on le lui souffle.

### 8.5 Les six critères du brief

| Critère | État |
|---|---|
| 1. Invariants métier définis | fait — P1 à P4 |
| 2. Preuves générées | fait — Kani |
| 3. Vérification indépendante | **partiel** : rejouable par quiconque, mais avec le même outil. Un second prouveur, ou la voie C, donnerait une vraie indépendance |
| 4. Liaison au binaire | fait — `token.proof.lock` porte les sha256 de la source, du binaire, de la spécification et du script, recoupés avec `contracts.lock`, après reconstruction du binaire |
| 5. Validation par le système de déploiement | **non fait** : `verify.sh --check` fait le contrôle, mais rien ne l'appelle. C'est l'étape 1 de la feuille de route |
| 6. Absence de régression | acquis par construction : aucun fichier existant modifié, `contracts.lock` inchangé |
| Contrat incorrect refusé | fait — §8.4 |

---

## 9. Risques, limites et niveau de garantie

**Ce qu'on peut affirmer à chaque étape**, et ce qu'il faut croire pour l'affirmer :

| Étape | Affirmation | Base de confiance |
|---|---|---|
| Aujourd'hui | « testé et audité » | les cas écrits ; les relecteurs |
| Maquette (A + Kani) | « ces propriétés valent pour tout appel du source, et le binaire déployé est celui de ce source » | modèle de l'hôte · `rustc`/LLVM · Chicory · Kani/CBMC/SAT · adéquation de la spécification |
| + test différentiel | idem, avec des indices contre une miscompilation | idem |
| + preuve sur le binaire (C) | « … pour tout appel **du binaire** » | modèle de l'hôte · sémantique WASM · Chicory · prouveur · spécification |
| + certificat Lean | idem, re-vérifiable par un noyau minimal | le solveur sort de la base ; le traducteur y entre |

Deux éléments ne sortent jamais de la base : **Chicory** (l'exécution réelle) et **l'adéquation de
la spécification**. Une preuve établit que le programme fait ce que la spécification dit, pas que
la spécification dit ce qu'on voulait. P1 à P4 ne disent rien, par exemple, d'un `approve` devancé
par une dépense — parce que personne ne l'a écrit.

Risques de mise en œuvre :

| Risque | Gravité | Parade |
|---|---|---|
| Le modèle de l'hôte diverge du Java après une évolution de `WasmVm` | élevée, silencieuse | test différentiel modèle ↔ `MapHostState` ; hash de `WasmVm.java` dans le fichier de preuve |
| Étiquette « prouvé » lue comme « sûr » | élevée | publier *les propriétés*, jamais un badge nu |
| Preuve vide (hypothèses contradictoires) | moyenne | harnais de non-vacuité obligatoires — la maquette en a |
| Explosion du solveur sur l'arithmétique 128 bits, boucle non bornée de `pair.rs` | moyenne | budget de temps ; repli sur un outil déductif |
| Dérive des versions d'outils (Kani suit un nightly) | moyenne | épingler la version dans le fichier de preuve ; rejouer en CI |
| Miscompilation `rustc`/LLVM | faible, non mesurée | test différentiel ; voie C |
| Faux sentiment d'indépendance (un seul outil) | faible | second prouveur sur les contrats critiques |

---

## 10. Recommandations

1. **Faisabilité** — acquise pour les contrats sans appel sortant, démontrée sur `token`. Probable
   mais non démontrée pour les contrats composés ; l'inconnue est le coût du solveur, pas le
   principe.
2. **Solutions adaptées** — Kani d'abord : seul outil qui accepte le source tel qu'il est écrit
   (`no_std`, `unsafe` à la frontière) sans rien changer à la chaîne. Verus ensuite, uniquement là
   où Kani cale. Aeneas/Lean seulement si un certificat indépendant du solveur devient une
   exigence. Prusti écarté.
3. **Cœur Java** — **aucune modification du consensus.** Deux ajouts en lecture seule :
   `GET /contract` expose le hash du code et les capacités tirées des imports ; le tableau de bord
   rapproche ce hash des modèles prouvés. Une tâche Gradle de cohérence dans `lib-vm`.
4. **Chaîne Rust** — rendre les sources lisibles par un prouveur avec `#[cfg(not(kani))]` (binaire
   inchangé, vérifié) ; ajouter Kani comme outil optionnel, à la manière de `compileContracts`.
   Ne pas introduire Cargo tant qu'aucun outil retenu ne l'exige.
5. **Hors chaîne ou sur chaîne** — hors chaîne. Sur chaîne, au plus un ancrage d'attestations dans
   des data boxes, qui ne vérifie rien.
6. **Garantie atteignable** — celle de la ligne « Maquette » du §9 dès maintenant ; la ligne « C »
   est l'objectif crédible à moyen terme. Une garantie de bout en bout, à la Rattle, ne l'est pas :
   ni le compilateur ni l'interpréteur ne sont vérifiés, et rien n'annonce qu'ils le seront.
7. **Maintenance** — un harnais par contrat (~380 lignes pour `token`, dont près de la moitié de
   modèle d'hôte réutilisable), à faire évoluer avec le contrat ; le modèle d'hôte à resynchroniser à
   chaque changement de l'ABI ; une montée de version de Kani à valider périodiquement. Le coût
   croît avec le nombre de contrats *distincts*, pas avec le nombre de déploiements.

### Feuille de route

Les charges sont des ordres de grandeur pour une personne familière du dépôt, pas des engagements.

| # | Étape | Touche | Consensus | Charge |
|---|---|---|---|---|
| 1 | Sources vérifiables sur place (`cfg`), harnais dans le crate, tâches Gradle `proveContracts` (option) et `verifyContractProofs` (toujours) | `lib-vm` | non | ~1 sem. |
| 2 | Modèle d'hôte partagé couvrant les 12 imports ; preuves de `launchpad`, `agent_wallet`, `amm`, `pair` ; banc d'essai du §7 | `lib-vm` | non | 3–6 sem., selon le solveur |
| 3 | Test différentiel binaire ↔ modèle ; hash du code et capacités sur `GET /contract` ; affichage tableau de bord | `lib-vm`, `app-node` | non | ~2 sem. |
| 4 | Instruction de la voie C (preuve sur le binaire) : outil existant ou exécution symbolique du sous-ensemble | étude | non | 2–4 sem. d'étude |
| 5 | Attestations en data boxes, format et outil portefeuille | `app-wallet` | non | ~2 sem. |
| 6 | Contrôles décidables supplémentaires au déploiement | `lib-vm`, `lib-core` | **oui**, hauteur d'activation | à décider après 3 |

Les étapes 1 à 5 sont réversibles et indépendantes du réseau en production. La décision à prendre
maintenant est l'étape 1, parce qu'elle modifie les sources des contrats (sans modifier leurs
binaires) et fait de la preuve une condition du build pour `token`.

---

## Références

- Code : [WasmVm](../../lib-vm/src/main/java/rhizome/vm/WasmVm.java),
  [WasmModuleGuard](../../lib-vm/src/main/java/rhizome/vm/WasmModuleGuard.java),
  [WasmContractProcessor](../../lib-vm/src/main/java/rhizome/vm/WasmContractProcessor.java),
  [contracts/README.md](../../lib-vm/contracts/README.md), [contracts](spec.md), [boxes](../boxes/spec.md)
- `WHITEPAPER.md` §5.4, §7.2, §7.5
- Outils : [Kani](https://github.com/model-checking/kani), [Verus](https://github.com/verus-lang/verus),
  [Creusot](https://github.com/creusot-rs/creusot), [Aeneas](https://github.com/AeneasVerif/aeneas),
  [Prusti](https://github.com/viperproject/prusti-dev), [Certora Sunbeam](https://docs.certora.com/en/latest/docs/sunbeam/index.html)
- Rattle (couverture de presse, non vérifiée sur pièces) :
  [The New Stack](https://thenewstack.io/anthropic-rattle-verified-language/),
  [DevOps.com](https://devops.com/anthropic-releases-rattle-a-rust-like-language-that-proves-code-correct-down-to-the-machine)
