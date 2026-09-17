# VocalHome — Passation backend : streaming audio depuis la montre

| | |
|---|---|
| Public | Développeur backend qui implémente le serveur WebSocket et n'a pas suivi le développement de l'app montre |
| Date | 2026-09-17 |
| Contrat | [`websocket-protocol.md`](websocket-protocol.md) v1 : brouillon rédigé côté app, à valider par le backend |
| Source de vérité | Le code du module `:wear`. Quand la doc et le code divergent, les deux sont indiqués et c'est le comportement du code qui est décrit |

**Convention de citation.** Chaque fait renvoie à `Fichier:ligne`. Les fichiers Kotlin sont désignés par leur seul nom (chemins complets au [§10](#10-références)). `protocole:N` = [`docs/websocket-protocol.md`](websocket-protocol.md), `plan:N` = [`docs/wear-implementation-plan.md`](wear-implementation-plan.md), `mock:N` = [`tools/mock-backend/mock_backend.py`](../tools/mock-backend/mock_backend.py). **[OkHttp]** signale un comportement de la bibliothèque OkHttp 4.12.0 (version fixée dans `gradle/libs.versions.toml:28`). Il a été vérifié en désassemblant la bibliothèque, pas dans le code de l'app.

---

## 0. En bref

- **Ce que fait la montre.** L'app Wear OS enregistre le micro et ouvre elle-même une WebSocket vers le backend, en Wi-Fi, en LTE ou via le proxy Bluetooth du téléphone, sans relais par le téléphone. **Un enregistrement = une connexion** (protocole:6, :16). La montre envoie `start` (JSON), puis, après `ready`, de l'audio PCM brut `pcm_s16le` mono en trames binaires d'environ 100 ms, puis `stop`. Elle attend ensuite `final` puis `done` (protocole:133-149).
- **Ce que le backend doit implémenter.** Un endpoint WebSocket (chemin par défaut `/ws/audio`) qui :
  - authentifie l'upgrade par `Authorization: Bearer` et répond HTTP 401 si ça échoue ;
  - répond `ready` rapidement, car la montre abandonne 12 s après le début de la connexion (Protocol.kt:41) ;
  - accepte l'audio en 16 kHz, et idéalement en 48 kHz et 44,1 kHz ;
  - renvoie des `partial` (facultatifs), puis exactement un `final` et un `done` après `stop`, et ferme en 1000.

  La checklist complète est au [§6](#6-checklist-dimplémentation-backend).
- **Statut du contrat.** [`websocket-protocol.md`](websocket-protocol.md) v1 est un **brouillon rédigé côté app, à valider ou amender par le backend**. Toute modification doit soit incrémenter `protocolVersion` (la montre envoie `1`), soit rester rétrocompatible (protocole:3-4, Protocol.kt:9).
- **Le client réel est plus précis que la doc**, et parfois différent : délais, fermetures, valeurs par défaut, `sessionId`. Le [§4](#4-comportement-exact-du-client) décrit ce que le serveur verra réellement. Le [§8](#8-questions-ouvertes-à-trancher-par-le-backend) liste les décisions à prendre.
- **Pas de reconnexion ni de reprise en v1.** Toute coupure termine la session côté montre. La doc impose de traiter une déconnexion brutale sans `stop` ni `cancel` comme une annulation sur le chemin "network too slow" (protocole:159). Cette passation recommande d'étendre la règle à toute déconnexion sans `stop` ni `cancel`, à confirmer ([§8.1](#8-questions-ouvertes-à-trancher-par-le-backend) Q3).
- **Tester.** Le mock Python [`mock_backend.py`](../tools/mock-backend/mock_backend.py) est une implémentation de référence exécutable du protocole : il ne transcrit pas, mais enregistre en WAV chaque session menée jusqu'à `stop` (mock:133-138). Par défaut, la montre vise `ws://127.0.0.1:8080/ws/audio`, joignable via `adb reverse tcp:8080 tcp:8080` (build.gradle.kts:35-37). C'est vrai seulement si l'APK a été compilé sans surcharge de `vocalhome.wsUrl` et qu'aucune URL n'a été enregistrée sur la montre : vérifiez l'URL dans l'écran Settings de la montre. Voir le [§9](#9-tester-le-backend-avec-la-montre).

---

## 1. Ce qui a été réalisé côté montre

| Élément | État v1 | Source |
|---|---|---|
| Déclencheurs | Bouton "Record" de l'app, Tile (bouton Record/Stop), Complication (types `SHORT_TEXT` "Rec"/"Stop" et `ICON`), action "Stop" de la notification. Tile et Complication ouvrent l'app, qui démarre l'enregistrement. Le déclencheur **n'apparaît pas sur le réseau** : tous passent par le même démarrage de session. | RecordingScreen.kt:287-302, MainTileService.kt:60-67, MainComplicationService.kt:34-47, RecordingNotifications.kt:44-49, Shortcuts.kt:12-17, ProtocolCodec.kt:19-31 |
| Service | Service de premier plan de type `microphone`. Une seule session à la fois. Pas de redémarrage automatique (`START_NOT_STICKY`). | AndroidManifest.xml:27-30, RecordingService.kt:91, :119-124, RecordingState.kt:148-154 |
| Streaming live | Le micro s'ouvre **avant** la connexion. L'audio capturé avant `ready` est mis en tampon puis envoyé d'un bloc à `ready`. Ensuite, l'envoi se fait au fil de l'eau. | RecordingSession.kt:418-463, :493, :566-569 |
| Transcription affichée | Chaque `partial` remplace le texte affiché. Le `final` s'affiche en fin de session. | RecordingSession.kt:303-306, :362-365, RecordingScreen.kt:380-393 |
| Réglages sur la montre | Écran "Backend" : URL du serveur, token (masqué), langue, Device ID en lecture seule, boutons "Save" et "Reset to defaults". | SettingsScreen.kt:134-216, strings.xml:51-61 |
| Écran éteint | Intention de conception, **non vérifiée sur appareil** : la capture et le streaming continuent (service de premier plan, wake lock partiel). Pendant une session active, l'app garde l'écran allumé (`FLAG_KEEP_SCREEN_ON`), ce qui rend une extinction en cours de session moins probable. | plan:1788-1789, :1860, MainActivity.kt:79-93, RecordingService.kt:60-62, :166, :206 |
| Hors périmètre v1 | Reconnexion ou reprise de session. Encodage `opus` (réservé, prévu en v2). Relais par le téléphone. Interface localisée (anglais uniquement). | protocole:16, :49, :155, :6, plan:1902 |

Non vérifié sur appareil : l'enregistrement continue-t-il quand l'app est balayée des récents, ou quand l'écran s'éteint en cours de session ? C'est l'intention de conception (plan:1480, :1789). Ces deux points figurent dans la passe de tests sur appareil (plan:1860), mais aucun résultat n'est consigné.

---

## 2. Architecture et flux

```mermaid
flowchart LR
    subgraph Montre["Montre Wear OS (module :wear)"]
        TRIG["App / Tile / Complication / Notification"] --> SVC["RecordingService (premier plan, microphone)"]
        SVC --> SESS["RecordingSession (une par enregistrement)"]
        MIC["Micro AudioRecord, PCM 16 bits mono"] --> SESS
        SESS --> WS["Client WebSocket OkHttp 4.12.0"]
    end
    WS <-->|"Wi-Fi / LTE / proxy Bluetooth du téléphone"| BACK["Backend WebSocket (à implémenter)"]
    BACK --> STT["Moteur speech-to-text"]
```

- **Connexion directe** montre → backend, sans intermédiaire applicatif (protocole:6). Wear peut basculer du Wi-Fi vers le proxy Bluetooth quand l'écran s'éteint (plan:1794). Le proxy Bluetooth est limite pour 256 kbit/s (plan:1795), et le client ne se reconnecte jamais (RecordingSession.kt:454) : une telle bascule en cours de session n'est pas gérée (§4.11).
- **Un enregistrement = une connexion WebSocket = un `sessionId`.** Le `sessionId` est un UUID aléatoire généré par la montre (RecordingSession.kt:51). Un nouvel essai ("Retry") crée une nouvelle session, donc une nouvelle connexion et un nouveau `sessionId`.
- **La montre prend toutes les initiatives** : elle ouvre la connexion, envoie `start`, streame, puis envoie `stop` ou `cancel`. Le serveur ne fait que répondre.
- **Le `deviceId`** identifie la montre d'une session à l'autre. C'est un UUID aléatoire persistant, pas un identifiant matériel (SettingsRepository.kt:89-97). Il est affiché dans les réglages de la montre sous "Device ID" (SettingsScreen.kt:185-197).

Séquence nominale, telle que le client la produit :

```mermaid
sequenceDiagram
    participant U as Utilisateur
    participant W as Montre
    participant S as Backend
    U->>W: Record
    Note over W: micro ouvert AVANT la connexion, audio mis en tampon
    Note over W: minuteur ready de 12 s armé
    W->>S: GET upgrade (Authorization: Bearer TOKEN si token non vide)
    S-->>W: 101 Switching Protocols
    W->>S: start (texte JSON)
    S-->>W: ready {"maxDurationMs": 60000}
    W->>S: rafale : trames binaires tamponnées pendant la connexion
    loop toutes les ~100 ms
        W->>S: trame binaire PCM (3200 octets à 16 kHz)
        S-->>W: partial (optionnel)
    end
    U->>W: Stop
    W->>S: dernière trame (éventuellement plus courte)
    W->>S: stop
    Note over W: attente de done : 10 s + arriéré en file (max 26 s)
    S-->>W: final
    S-->>W: done
    W->>S: close 1000 "done"
    S-->>W: close 1000
```

---

## 3. Le contrat WebSocket

La source de vérité du contrat est [`websocket-protocol.md`](websocket-protocol.md) (v1). Cette section le résume. Là où le client réel diverge ou précise la doc, voir le §4 et le §8.

### 3.1 Connexion et règles générales

| Point | Contrat v1 | Source |
|---|---|---|
| URL | `ws(s)://<host>:<port>/ws/audio`, configurable sur la montre ; `wss://` en release | protocole:13 |
| Auth | `Authorization: Bearer <token>` sur la requête d'upgrade | protocole:14 |
| Échec d'auth | Simple **HTTP 401**, aucune WebSocket ouverte | protocole:15 |
| Portée | Un enregistrement = une connexion. Pas de reconnexion ni de reprise | protocole:16 |
| Keepalive | Le client envoie un ping toutes les 15 s, le serveur répond par un pong | protocole:17 |
| Timeout de `start` | Le serveur ferme en `1008` si `start` n'arrive pas dans les **5 s** qui suivent l'upgrade | protocole:18 |
| Trames texte | Objets JSON UTF-8 avec un champ `"type"` obligatoire. Les deux côtés ignorent les champs inconnus | protocole:22-23 |
| Trames binaires | Audio uniquement | protocole:23 |
| Limites du client | Trame texte serveur de plus de 1 000 000 caractères UTF-16 : ignorée. `error.code` est tronqué à 64 caractères, `error.message` à 200 | protocole:25-32 |

### 3.2 Client → serveur

**`start`** : message texte, le premier, envoyé une seule fois.

```json
{
  "type": "start",
  "protocolVersion": 1,
  "sessionId": "8f0c2a1e-3b7d-4c1a-9a55-0c7f4e2d9b10",
  "deviceId": "3c1d7e52-...",
  "format": { "encoding": "pcm_s16le", "sampleRate": 16000, "channels": 1 },
  "language": "fr-FR"
}
```

| Champ | Type JSON | Règle | Source |
|---|---|---|---|
| `protocolVersion` | number | `1` | Protocol.kt:9, ProtocolCodec.kt:21 |
| `sessionId` | string | UUID aléatoire propre à l'enregistrement, réutilisé dans `stop` et `cancel` | RecordingSession.kt:51, :470, :604, :664 |
| `deviceId` | string | UUID aléatoire persistant. Une réinstallation ou un effacement des données de l'app en génère un nouveau (pas de sauvegarde) | SettingsRepository.kt:89-97, AndroidManifest.xml:15-20 |
| `format.encoding` | string | `"pcm_s16le"` uniquement (`opus` est réservé) | Protocol.kt:10, protocole:49 |
| `format.sampleRate` | number | Fréquence **réellement capturée** : 16000, sinon 48000, sinon 44100 | Protocol.kt:14, RecordingSession.kt:448, :470 |
| `format.channels` | number | `1` | Protocol.kt:56 |
| `language` | string, optionnel | Tag BCP-47. **Par défaut la clé est absente** : le réglage est vide, et un réglage vide omet la clé (ni `null` ni `""`) | ProtocolCodec.kt:31, SettingsRepository.kt:20, :26 |

**Audio** (trames binaires) : échantillons PCM bruts, signés 16 bits little-endian, mono, au format annoncé dans `start`. Toute taille paire est valide. Le client envoie environ 100 ms par trame, **uniquement après `ready`**. L'audio capturé avant `ready` est mis en tampon puis envoyé dans l'ordre (protocole:55-59).

**`stop`** : l'utilisateur a fini de parler. Aucune trame audio ne suit. Le client attend `final` puis `done` (protocole:61-69).

```json
{ "type": "stop", "sessionId": "8f0c2a1e-3b7d-4c1a-9a55-0c7f4e2d9b10" }
```

**`cancel`** : abandon (par l'utilisateur ou suite à un échec local). Le serveur jette la session et n'envoie **pas** de `final` (protocole:71-76).

```json
{ "type": "cancel", "sessionId": "8f0c2a1e-3b7d-4c1a-9a55-0c7f4e2d9b10" }
```

La montre sérialise ses JSON de façon compacte. **L'ordre des clés n'est pas garanti** (ProtocolCodec.kt:16-45).

### 3.3 Serveur → client

| Message | Exemple | Sémantique | Source |
|---|---|---|---|
| `ready` | `{"type":"ready","sessionId":"8f0c…","maxDurationMs":60000}` | `start` accepté, le serveur est prêt pour l'audio. `maxDurationMs` est la durée maximale : quand elle est atteinte, le client envoie `stop` de lui-même | protocole:80-85 |
| `partial` | `{"type":"partial","sessionId":"8f0c…","text":"allume la lumière du"}` | Hypothèse intermédiaire, de 0 à n messages. **Remplace** la précédente (ce n'est pas un delta) | protocole:87-91 |
| `final` | `{"type":"final","sessionId":"8f0c…","text":"allume la lumière du salon"}` | Transcription complète. **Exactement un** par session réussie, envoyé **après** réception de `stop` | protocole:93-97 |
| `error` | `{"type":"error","sessionId":"8f0c…","code":"bad_format","message":"sampleRate 8000 not supported","fatal":true}` | Voir le tableau ci-dessous. `sessionId` peut être absent avant un `start` valide. Après une erreur fatale, le serveur ferme | protocole:99-114 |
| `done` | `{"type":"done","sessionId":"8f0c…"}` | Fin de session, puis le serveur ferme en 1000 | protocole:116-120 |

Codes d'erreur du contrat (protocole:103-111) :

| `code` | Signification | Fatal en général | Fermeture |
|---|---|---|---|
| `bad_format` | `format` non supporté, nombre d'octets impair, audio avant `start` | oui | 1008 |
| `unsupported_version` | `protocolVersion` non supportée | oui | 1008 |
| `unsupported_language` | `language` non supportée | oui | 1008 |
| `transcription_failed` | Échec du moteur speech-to-text | oui | 1011 |
| `timeout` | Pas de `start` dans les 5 s, ou pas d'audio pendant trop longtemps | oui | 1008 |
| `too_long` | `maxDurationMs` dépassée : le serveur n'accepte plus d'audio mais envoie quand même `final` + `done` | **non** | aucune |
| `internal` | Erreur serveur inattendue | oui | 1011 |

### 3.4 Codes de fermeture du contrat

| Code | Qui | Quand (selon la doc) | Source |
|---|---|---|---|
| `1000` | les deux | Fin normale : après `done`, après `cancel`, ou quand le client n'a pas reçu `done` à temps | protocole:126 |
| `1001` | client | App ou service détruit pendant une session | protocole:127 |
| `1008` | serveur | Violation de politique ou de protocole | protocole:128 |
| `1011` | serveur | Erreur interne | protocole:129 |

Le client utilise en réalité plus de cas que ce tableau, et ferme parfois sans aucune trame close : voir le §4.8.

---

## 4. Comportement exact du client

Cette section décrit ce que le serveur verra réellement.

Noms des états du client utilisés ci-dessous (RecordingSession.kt:235-241) :

| État | Signification |
|---|---|
| `Preparing` | Ouverture du micro, pas encore de connexion |
| `Connecting` | Connexion en cours ou socket ouverte, `ready` pas encore reçu |
| `Recording` | `ready` reçu, audio en streaming |
| `Finalizing` | Arrêt déclenché, y compris par un Stop pressé avant `ready`. Attente de `final` et `done` |

### 4.1 Connexion et en-têtes

**Ordre des opérations.**

1. Le micro est ouvert d'abord (RecordingSession.kt:419).
2. Puis la connexion est lancée (RecordingSession.kt:454).
3. Le minuteur `ready` est armé juste après (RecordingSession.kt:462).
4. `start` part **dès l'ouverture de la socket**, quel que soit l'état de l'écran, même si l'utilisateur a déjà pressé Stop (RecordingSession.kt:466-475).

Conséquence : si le micro échoue (permission, micro occupé), **aucune connexion** n'est tentée (RecordingSession.kt:418-439).

**URL.**

- L'URL est utilisée telle quelle. Le client **n'impose aucun chemin** : `/ws/audio` n'est que la valeur par défaut et le texte d'aide (SettingsRepository.kt:127-133, strings.xml:58).
- La validation des réglages exige un schéma `ws:` ou `wss:` (casse indifférente), puis une URL que le parseur d'OkHttp accepte (SettingsRepository.kt:124-133).
- En release, `ws://` est refusé : "This build requires a wss:// URL" (SettingsRepository.kt:134, strings.xml:59).

**TLS.** Aucune personnalisation dans le code : ni pinning, ni `hostnameVerifier`, ni `connectionSpecs`, ni `sslSocketFactory` (OkHttpTranscriptionClient.kt:70-81). Le manifeste ne déclare pas de `networkSecurityConfig` (AndroidManifest.xml:17-25 ; `res/xml` ne contient que les règles de sauvegarde) et `targetSdk` vaut 36 (build.gradle.kts:30). Conséquences :

- Seuls les certificats chaînés à une CA **système** (publique) sont acceptés. Les CA installées par l'utilisateur sont ignorées : c'est le défaut d'Android pour un `targetSdk` ≥ 24, un comportement de la plateforme et non du code de l'app. Un certificat auto-signé ou d'une CA privée (mkcert, CA d'entreprise) échoue donc même si la CA est installée sur la montre : "Can't reach the server", avec le message d'erreur SSL en détail.
- Pour des tests locaux en `wss://`, utilisez un certificat reconnu publiquement, ou `ws://` avec un build debug.
- Versions TLS acceptées : **1.2 et 1.3** uniquement (spécifications par défaut `MODERN_TLS` et `CLEARTEXT`, non modifiées) [OkHttp].

**Requête d'upgrade.** Requête `GET` en HTTP/1.1 uniquement : OkHttp force `ONLY_HTTP1` pour les WebSockets, donc pas de HTTP/2 [OkHttp].

| En-tête | Valeur | Origine |
|---|---|---|
| `Authorization` | `Bearer <token>`, **uniquement si le token n'est pas vide**. Le token par défaut est vide pour **tous** les types de build, release compris, sauf surcharge à la compilation : un build sans réglage n'envoie donc **pas** cet en-tête | OkHttpTranscriptionClient.kt:37-39, build.gradle.kts:27-39 |
| `Upgrade` | `websocket` | [OkHttp] |
| `Connection` | `Upgrade` | [OkHttp] |
| `Sec-WebSocket-Key` | Aléatoire, en base64 | [OkHttp] |
| `Sec-WebSocket-Version` | `13` | [OkHttp] |
| `Sec-WebSocket-Extensions` | `permessage-deflate` (sans paramètre), **à chaque upgrade** | [OkHttp] |
| `Host` | Hôte de l'URL | [OkHttp] |
| `Accept-Encoding` | `gzip` | [OkHttp] |
| `User-Agent` | `okhttp/4.12.0` | [OkHttp] |

- Jamais envoyés : `Origin`, `Sec-WebSocket-Protocol` (pas de sous-protocole) et `Cookie` (pas de cookie jar) [OkHttp] (OkHttpTranscriptionClient.kt:70-81).
- Le token est nettoyé des espaces en début et fin. Seuls les caractères 0x20 à 0x7E sont acceptés : un espace **à l'intérieur** du token est donc possible (SettingsRepository.kt:17, :135-137).

**Vérifications faites par le client sur la réponse 101** [OkHttp] :

- **Statut.** Il doit valoir exactement 101.
- **`Connection` et `Upgrade`.** La valeur **entière** de `Connection` doit être `Upgrade`, et celle de `Upgrade` doit être `websocket` (casse indifférente). `Connection: Upgrade, keep-alive` est **refusé**. Attention aux reverse proxies.
- **`Sec-WebSocket-Accept`.** Il doit être correct (RFC 6455).
- **Si le serveur accepte `permessage-deflate`** :
  - la réponse ne doit contenir **aucun** `client_max_window_bits` ;
  - `server_max_window_bits` doit rester entre 8 et 15 ;
  - aucun paramètre inconnu n'est toléré.

  Sinon OkHttp **accepte quand même** le 101, met aussitôt en file un close **1010** avec la raison `"unexpected Sec-WebSocket-Extensions in response header"`, puis ouvre la socket : voir le cas particulier sous le tableau des échecs ci-dessous.
- **Compression.** Le client ne compresse jamais ses propres trames (OkHttpTranscriptionClient.kt:77-78). Il sait décompresser les trames du serveur si l'extension est négociée [OkHttp].

**Échecs avant l'ouverture.** La session ne réessaie pas (RecordingSession.kt:477-487, OkHttpTranscriptionClient.kt:261-272). OkHttp applique toutefois ses relances automatiques à la requête d'upgrade, car le code n'en désactive aucune (ni `followRedirects(false)`, ni `followSslRedirects(false)`, ni `retryOnConnectionFailure(false)`, OkHttpTranscriptionClient.kt:70-81) [OkHttp] :

- **Redirections** 300, 301, 302, 303, 307 et 308 avec `Location` : suivies silencieusement, jusqu'à 20. La montre ne voit jamais le 3xx.
- **`Authorization` supprimé** si la redirection change de schéma, d'hôte ou de port. La cible reçoit alors un upgrade sans token et répond normalement 401 : la montre affiche "Access token rejected (401)" alors que le token est bon.
- **408** : requête renvoyée une fois (sauf `Retry-After` positif). Cette relance n'existe que parce que `retryOnConnectionFailure` est activé.
- **503 avec `Retry-After: 0`** : requête renvoyée une fois.
- **407 sans proxy** : `ProtocolException`, remontée comme échec réseau et non comme `HTTP 407`.
- **401** : aucune relance (pas d'`Authenticator` configuré).

Seul le statut **final** différent de 101 arrive à l'app. Le serveur peut donc recevoir deux fois le même `GET` d'upgrade.

| Réponse ou incident | Erreur côté client |
|---|---|
| HTTP **401** exactement | `Unauthorized` |
| Autre statut final que 101 (403, 404, 500…), après les relances ci-dessus | `ConnectionFailed("HTTP <code>")` |
| Pas de réponse (DNS, TCP, TLS, timeout), 407 sans proxy, ou 101 dont `Connection`, `Upgrade` ou `Sec-WebSocket-Accept` est invalide | `ConnectionFailed(<message de l'exception, 200 caractères max>)` |

**Cas particulier : 101 avec un `Sec-WebSocket-Extensions` invalide.** Ce n'est **pas** un échec avant ouverture [OkHttp] :

1. OkHttp vide sa file d'envoi, met en file close **1010** `"unexpected Sec-WebSocket-Extensions in response header"`, puis signale quand même l'ouverture.
2. La montre tente d'envoyer `start`. L'envoi est refusé, car un close est déjà en file, mais le client considère `start` comme envoyé (valeur de retour ignorée). Le serveur reçoit donc le 101, puis un close 1010, et **jamais** de `start` (RecordingSession.kt:466-475).
3. Si le serveur répond au close : "Connection lost" (RecordingSession.kt:278-279). S'il l'ignore : "The server did not answer in time" au bout de 12 s, puis coupure 2 s plus tard (RecordingSession.kt:273-276, :661-666, OkHttpTranscriptionClient.kt:204-216).

`retryOnConnectionFailure` reste activé. Il sert au repli entre routes lors de la connexion initiale (IPv6 vers IPv4, plusieurs enregistrements A) et à la relance du 408 décrite ci-dessus, pas à retenter une session (OkHttpTranscriptionClient.kt:79-80) [OkHttp].

### 4.2 Délais

| Délai | Valeur | Point de départ | Effet à l'expiration | Source |
|---|---|---|---|---|
| `connectTimeout` | 10 000 ms | Chaque tentative de connexion TCP, **route par route**. Ne couvre ni le DNS (aucun délai) ni la poignée de main TLS (bornée par `readTimeout`) | Échec avant ouverture : "Can't reach the server". Avec plusieurs routes (AAAA + A, plusieurs A), chaque tentative a ses propres 10 s : le ready timeout de 12 s peut expirer avant, et l'écran affiche alors "The server did not answer in time". Ne publiez pas d'enregistrement AAAA que le réseau de la montre ne peut pas joindre | Protocol.kt:34, OkHttpTranscriptionClient.kt:71, :74, :79-80, RecordingSession.kt:454, :462, [OkHttp] |
| `readTimeout` | 10 000 ms | Poignée de main TLS et réponse à l'upgrade. Une fois la socket ouverte : **à l'intérieur de chaque trame serveur**, pas entre les trames (l'attente du premier octet d'une trame est illimitée). Le commentaire du code dit qu'OkHttp le désactive à l'ouverture : c'est vrai du délai de la socket, pas de celui appliqué au flux de lecture | Avant ouverture : "Can't reach the server". Après : échec de la socket, "Connection lost" (ou transcription affichée si `final` était déjà reçu) | OkHttpTranscriptionClient.kt:72-74, [OkHttp] |
| `writeTimeout` | 10 s | **Chaque écriture**, y compris sur la socket ouverte | Écriture bloquée sans progrès pendant 10 s : échec de la socket, "Connection lost" (ou transcription affichée si `final` était déjà reçu). En `Recording`, la contre-pression (2 s) se déclenche en général avant. En `Finalizing`, il n'y a pas de contre-pression : un blocage de 10 s pendant l'envoi du flush ou des dernières trames finit en "Connection lost", pas en stop timeout | OkHttpTranscriptionClient.kt:75, RecordingSession.kt:388-389, :498, :649-658, [OkHttp] |
| **Ready timeout** | **12 000 ms** | Juste après l'appel de connexion. Couvre DNS, TCP, TLS, l'upgrade **et** `start`→`ready`. N'est pas relancé à l'ouverture de la socket | Si `start` est déjà parti : `cancel` puis close 1000 `"ready timeout"`. Sinon : coupure brutale sans trame. Écran : "The server did not answer in time" | Protocol.kt:41, RecordingSession.kt:462, :273-276, :661-669 |
| Tampon pré-`ready` | 14 s d'audio | Début de la capture | Même effet que le ready timeout. En pratique le minuteur de 12 s expire avant | RecordingSession.kt:450, :506-513, :763 |
| Ping client | Toutes les **15 000 ms**, charge utile vide | Ouverture | Si le pong du ping précédent n'est pas arrivé au ping suivant, la socket échoue. Écran : "Connection lost" (ou transcription affichée si `final` était déjà reçu) | Protocol.kt:20, OkHttpTranscriptionClient.kt:76, [OkHttp] |
| **Attente de `done` après `stop`** | **10 000 ms + min(arriéré en file converti en durée audio, 16 000 ms)**, donc 26 000 ms au pire | Mise en file de `stop`, **pas** sa lecture par le serveur. L'arriéré ne compte que la file d'OkHttp, convertie au rythme temps réel : ni le tampon d'envoi du noyau (plusieurs secondes d'audio à 16 kHz, plan:1796), ni un lien plus lent que le temps réel ne sont pris en compte. Les 10 s après lecture de `stop` sont donc un cas favorable, pas une garantie | close 1000 `"stop timeout"`, **sans** `cancel`. Transcription affichée si `final` est déjà reçu, sinon "No transcript received in time" | Protocol.kt:26, :71, RecordingSession.kt:376-386, :604-606, :615-619, :772-773, OkHttpTranscriptionClient.kt:149, protocole:67-69 |
| Filet de sécurité durée | `maxDurationMs` + 2 000 ms | Réception de `ready` | Déclenche la séquence d'arrêt (`stop`) si les trames n'arrivent plus | RecordingSession.kt:577-581, :766 |
| Grâce de fermeture | 2 000 ms | Chaque appel `close()` du client, pas l'écriture de la trame | Coupure TCP brutale si la fermeture n'est pas terminée | Protocol.kt:44, OkHttpTranscriptionClient.kt:151-160, :204-216 |
| Contre-pression | Plus de 2 s d'audio dans la file d'envoi, avec une marge dégressive après le flush | Vérifiée après chaque trame live en `Recording` | `cancel` + close 1000 `"network too slow"`, puis coupure brutale 2 s plus tard | Protocol.kt:29, RecordingSession.kt:498, :540-550, :782-804 |
| Bouton Cancel en `Finalizing` | Actif après 1 000 ms | Entrée en `Finalizing` | Permet un `cancel` **après** `stop` | RecordingScreen.kt:69, :173-182 |

Côté serveur, la doc prévoit le timeout de `start` à 5 s (protocole:18). Le client envoie `start` dès l'ouverture, donc ce timeout ne se déclenche que si le client est anormalement lent ou disparu. Elle autorise aussi un timeout d'inactivité audio (`error` `timeout` puis close 1008, protocole:109), sans valeur fixée. Il doit dépasser la rafale pré-`ready` (~14 s d'audio d'un coup, protocole:158, RecordingSession.kt:450, :763) et tolérer l'intervalle entre `stop` et `final`, où le client n'envoie pas d'audio (§7.5).

Le serveur doit aussi **lire la socket en continu**. Ne jamais suspendre la lecture 10 s ou plus (par exemple un speech-to-text synchrone dans la boucle de lecture) tant que la montre peut encore envoyer : ses écritures échoueraient au bout de 10 s (`writeTimeout`).

### 4.3 Audio

**Format et capture.**

- Le format est `pcm_s16le`, mono, à la fréquence réellement capturée.
- Fréquences essayées dans l'ordre **16000, 48000, 44100** (Protocol.kt:14, AudioRecordCapture.kt:36-44).
- Pour chaque fréquence, la source `VOICE_RECOGNITION` est essayée avant `MIC`. Selon le commentaire du code, `VOICE_RECOGNITION` est réglée pour la reconnaissance vocale, sans AGC ni réduction de bruit (AudioRecordCapture.kt:175-179).
- Si une autre app monopolise le micro et que l'enregistrement ne démarre pas réellement, la configuration est rejetée et la suivante est essayée. Si aucune ne fonctionne, la session échoue localement en "Microphone unavailable", **sans connexion** (AudioRecordCapture.kt:132-137, :44-46, :64-67, RecordingSession.kt:418-439). Le serveur ne peut recevoir du silence que si le système rend muette une capture qui se déclare active : le `final` a alors un texte vide (plan:1841).

| `sampleRate` | Ordre d'essai | Trame de 100 ms | Débit | Tampon pré-`ready` max (14 s) | Seuil "network too slow" (2 s) |
|---|---|---|---|---|---|
| 16000 | 1 | 3 200 octets | 32 000 octets/s (256 kbit/s) | 448 000 octets | 64 000 octets |
| 48000 | 2 | 9 600 octets | 96 000 octets/s (768 kbit/s) | 1 344 000 octets | 192 000 octets |
| 44100 | 3 | 8 820 octets | 88 200 octets/s (705,6 kbit/s) | 1 234 800 octets | 176 400 octets |

Sources : Protocol.kt:60-69, RecordingSession.kt:450, :795.

**Tailles de trame.** Une trame audio fait normalement une taille fixe de 100 ms (Protocol.kt:63). Deux trames peuvent être plus courtes :

- **La dernière trame avant `stop`** : le reliquat de capture, arrondi à une taille paire. Elle fait entre 2 octets et taille de trame − 2 octets, soit 3 198 octets au plus à 16 kHz (PcmFrameReader.kt:47-49).
- **La trame qui atteint `maxDurationMs`** : elle est tronquée pour que le total envoyé ne dépasse pas la limite (RecordingSession.kt:523-529).

Le client n'envoie **jamais** de trame vide ni de trame de taille impaire (OkHttpTranscriptionClient.kt:121-125).

**Rafale pré-`ready`.**

- Aucun audio ne part avant `ready`, même quand la socket est ouverte (RecordingSession.kt:493).
- À `ready`, tout le tampon est envoyé immédiatement, dans l'ordre, trame par trame. Les trames de 100 ms d'origine ne sont pas fusionnées (RecordingSession.kt:566-569).
- Le serveur reçoit donc, **plus vite que le temps réel**, tout l'audio capturé pendant la connexion : jusqu'à ~12 s en pratique (le ready timeout expire avant), 14 s au maximum théorique (RecordingSession.kt:450, protocole:158).
- Le flux temps réel reprend ensuite.

**Après `stop`**, l'audio est jeté (RecordingSession.kt:502). Trames binaires reçues **du** serveur : ignorées (OkHttpTranscriptionClient.kt:237-239).

### 4.4 Durée maximale (`maxDurationMs`)

**Lecture de la valeur** (ProtocolCodec.kt:85, :112, RecordingSession.kt:557-564) :

- Elle doit être un **nombre JSON strictement positif**. Une valeur fractionnaire est tronquée à l'entier.
- Absente, `null`, `0`, négative ou non numérique (par exemple la chaîne `"60000"`) : le client prend **60 000 ms**. La doc ne mentionne que le cas "omis" (protocole:85).
- Elle est utilisée **telle quelle** par la session, sans plafond ni marge. Seul le wake lock du service est plafonné, à 24 h + 40 s (RecordingService.kt:204-206, :268, :271, :281-282).

**Comptage.**

- Le client compte les octets audio **effectivement envoyés** (`sentBytes`), **y compris le tampon pré-`ready`** une fois vidé (RecordingSession.kt:536, :568). La question reste ouverte côté backend (§8.1 Q1).
- La limite vaut `maxBytes = bytesForMillis(maxDurationMs)`, arrondie à l'échantillon entier (Protocol.kt:66-69, RecordingSession.kt:560-564).

**Déclenchement de l'arrêt.**

- L'arrêt se déclenche **dès que `sentBytes` atteint exactement `maxBytes`**. La dernière trame est tronquée, puis `stop` part (RecordingSession.kt:499, :584).
- Le flush pré-`ready` peut à lui seul atteindre la limite. Dans ce cas `stop` part juste après `ready`, sans trame live.
- Le filet de sécurité envoie aussi `stop` `maxDurationMs` + 2 s après `ready` si les trames cessent d'arriver (RecordingSession.kt:577-581).
- Un `stop` peut donc arriver avec moins d'audio que `maxDurationMs`, voire **sans aucune trame audio (0 octet)** : Stop pressé avant `ready` sans audio capturé, ou filet de sécurité quand le micro ne livre aucune trame. Répondre quand même `final` (texte vide) + `done` (RecordingSession.kt:566-569, :577-581, :599-607, PcmFrameReader.kt:48-49).

### 4.5 Stop

**Déclencheurs** (tous aboutissent à la même séquence, une seule fois) :

- Stop utilisateur (RecordingSession.kt:323).
- Limite `maxBytes` atteinte (RecordingSession.kt:499, :584).
- Filet de sécurité (RecordingSession.kt:323, :398).
- `error` `too_long` non fatale reçue en `Recording` (RecordingSession.kt:315).
- `final` reçu en `Recording`, avant `stop` (RecordingSession.kt:308-311).
- Réception de `ready` après un Stop pressé avant `ready` (RecordingSession.kt:584).

**Séquence** (RecordingSession.kt:591-607) :

1. Arrêt du micro. L'attente du thread de capture est plafonnée à 1 000 ms (AudioRecordCapture.kt:70-84, :173).
2. Envoi des **dernières trames audio**.
3. Envoi de `stop`, **une seule fois** même si l'utilisateur appuie plusieurs fois.
4. Armement du minuteur d'attente de `done` (§4.2).

**Stop pressé avant `ready`** (RecordingSession.kt:266-271, :583-584) :

- Rien n'est envoyé tout de suite, et `start` part quand même à l'ouverture de la socket.
- Le ready timeout de 12 s reste armé.
- À `ready`, le client envoie tout le tampon puis `stop`.

**Expiration de l'attente de `done`** : le client envoie close 1000 `"stop timeout"`, sans `cancel`. Si un `final` est déjà arrivé, la session se termine **avec succès** (RecordingSession.kt:376-386).

### 4.6 Cancel

`cancel` n'est envoyé **que si `start` est déjà parti et qu'aucune erreur fatale n'a été reçue**. Il est **toujours suivi immédiatement** d'un close initié par le client. Sinon, le client coupe la socket brutalement, sans aucune trame (RecordingSession.kt:661-669). **Exception : la destruction du service** tente toujours close 1001 `"service destroyed"`, avec `cancel` seulement si `start` est parti. Le serveur peut donc voir un close 1001 sans `start` (RecordingSession.kt:161-168, RecordingSessionTest.kt:1081-1089).

Toute fermeture initiée par le client (`cancel`, `done`, stop timeout…) est **best effort** : elle est mise en file derrière l'arriéré audio d'OkHttp, et la socket est coupée 2 s après l'appel `close()`. Après une grosse rafale pré-`ready` sur un lien lent, le serveur peut donc observer une déconnexion brutale dans n'importe lequel des cas ci-dessous, pas seulement sur "network too slow" (OkHttpTranscriptionClient.kt:149, :151-160, :204-216, RecordingSession.kt:782-803).

| Cas | Ce que voit le serveur | Source |
|---|---|---|
| Cancel utilisateur (en `Connecting`, `Recording` ou `Finalizing`, **y compris après `stop`**, ou **avant `ready`**) | `cancel` + close 1000 `"cancel"` | RecordingSession.kt:284-287, :333-336, :400-403 |
| Cancel utilisateur avant l'ouverture de la socket | Coupure brutale, aucune trame | RecordingSession.kt:667 |
| Ready timeout ou débordement du tampon pré-`ready` | `cancel` + close 1000 `"ready timeout"` (coupure brutale si `start` n'est pas parti) | RecordingSession.kt:273-276, :391-396, :506-513 |
| Erreur micro en cours de session (`Connecting` ou `Recording` ; ignorée en `Finalizing`) | `cancel` + close 1000 `"microphone error"` (coupure brutale si `start` n'est pas parti). Écran : "Microphone unavailable" ou message de permission (§5) | RecordingSession.kt:289-293, :338-342, :406, :727-734 |
| Réseau trop lent | `cancel` + close 1000 `"network too slow"`, **en file derrière l'arriéré audio**. Le client coupe la socket 2 s plus tard, donc le serveur observe **en général une déconnexion brutale sans `cancel`** | RecordingSession.kt:540-550, protocole:159 |
| Erreur interne du client | `cancel` + close 1000 `"internal error"` (coupure brutale si `start` n'est pas parti, rien si aucune connexion n'existe) | RecordingSession.kt:182-197, RecordingSessionTest.kt:839-849 |
| Service détruit pendant la session | `cancel` (si `start` est parti et sans erreur fatale) puis close **1001** `"service destroyed"`, même avant l'ouverture de la socket. La fermeture peut aussi finir en coupure brutale au bout de 2 s | RecordingSession.kt:154-172, Protocol.kt:47 |
| Processus tué, montre hors réseau | Rien : silence ou coupure TCP | plan:222 |

Le client **n'attend pas** la fermeture du serveur après `cancel`. Il est déjà dans un état terminal, et tout message serveur ultérieur est ignoré (RecordingSession.kt:181).

### 4.7 Erreurs serveur (`error`)

**Lecture des champs** (ProtocolCodec.kt:92-100) :

| Champ | Lecture par le client |
|---|---|
| `code` | La chaîne reçue, ou `"internal"` si le champ est absent ou n'est pas une chaîne. Tronqué à 64 caractères |
| `message` | La chaîne reçue, ou `""`. Tronqué à 200 caractères |
| `fatal` | Pris en compte **seulement si c'est un booléen JSON**. Sinon (absent, `null`, `"true"`, `0`), vaut **`code != "too_long"`** |

Conséquence : `{"type":"error"}` seul est lu comme une erreur fatale `internal`.

**Traitement selon le type d'erreur :**

- **Erreur fatale** (tout état actif) :
  - dès qu'il **traite** l'`error`, le client coupe **immédiatement la TCP**, sans `cancel` ni trame close (RecordingSession.kt:638-647) ;
  - l'écran affiche "Server error: <code>", avec `message` sur une ligne de détail ;
  - **ordre non déterministe** : le thread de lecture d'OkHttp poste l'`error` dans la file de la session, puis lit aussitôt la trame close du serveur et met en file un écho close 1000 si la socket n'est pas encore annulée. La session ne traite l'`error` qu'ensuite, sur son propre thread. Trois issues sont possibles, aucune n'est le cas normal : coupure TCP sans close, écho 1000 à raison vide puis coupure, ou écho mis en file mais tué par la coupure avant d'être écrit (OkHttpTranscriptionClient.kt:162-165, :222-234, :241-252, RecordingSession.kt:118-120, :638-647, RecordingService.kt:54-56). La fréquence de chaque issue n'a pas été mesurée ;
  - jusqu'au traitement de l'`error`, le client continue : les événements déjà en file passent avant (FIFO). Le serveur peut donc encore recevoir, **après** son `error` et même après son close, des trames audio, `stop`, ou `cancel` + close 1000 `"cancel"`. Il doit les jeter sans les traiter comme une nouvelle violation (RecordingSession.kt:61, :323, :333-336, :490-500).
- **`too_long` non fatale** :
  - en `Recording`, elle déclenche la séquence d'arrêt : dernières trames puis `stop` (RecordingSession.kt:313-317) ;
  - en `Connecting` et en `Finalizing`, elle est **ignorée** (RecordingSession.kt:260-261, :372-373) ;
  - un `too_long` avec `"fatal": true` est traité comme une erreur fatale (RecordingSession.kt:314).
- **Autre erreur non fatale** : ignorée silencieusement dans tous les états, rien n'est affiché (RecordingSession.kt:260-261, :316, :372-373).

### 4.8 Fermetures observables côté serveur

| Situation | Ce que reçoit le serveur | Source |
|---|---|---|
| Le client reçoit `done` | close 1000 `"done"`, envoyé **immédiatement** par le client, donc potentiellement **croisé** avec le close du serveur. Si le close du serveur est lu en premier, le serveur reçoit plutôt l'écho 1000 avec une raison vide | RecordingSession.kt:624, OkHttpTranscriptionClient.kt:241-254 |
| Attente de `done` expirée | close 1000 `"stop timeout"` (pas de `cancel`) | RecordingSession.kt:377 |
| Cancel utilisateur | `cancel` + close 1000 `"cancel"`, ou coupure brutale si `start` n'est pas parti | RecordingSession.kt:285, :334, :401, :667 |
| Ready timeout ou tampon pré-`ready` plein | `cancel` + close 1000 `"ready timeout"`, ou coupure brutale si `start` n'est pas parti | RecordingSession.kt:274, :392, :511 |
| Erreur micro | `cancel` + close 1000 `"microphone error"`, ou coupure brutale si `start` n'est pas parti | RecordingSession.kt:291, :340, :667 |
| Réseau trop lent | En théorie `cancel` + close 1000 `"network too slow"`. En pratique, **coupure TCP brutale** | RecordingSession.kt:547 |
| Erreur interne du client | `cancel` + close 1000 `"internal error"`, ou coupure brutale si `start` n'est pas parti | RecordingSession.kt:188, :667 |
| Service détruit | `cancel` (seulement si `start` est parti) + close **1001** `"service destroyed"`, même sans `start` | RecordingSession.kt:161-168 |
| Réponse à **toute** trame close du serveur | Écho **1000 avec une raison vide**, quel que soit le code envoyé par le serveur (1008 ou 1011 reviennent en 1000). Pas d'écho si le client a déjà mis sa propre trame close en file [OkHttp] | OkHttpTranscriptionClient.kt:241-254 |
| Après une `error` fatale | Non déterministe : coupure TCP **sans trame close**, ou écho close 1000 à raison vide puis coupure (§4.7) | RecordingSession.kt:638-647, OkHttpTranscriptionClient.kt:241-252 |
| Close client resté sans réponse | Coupure brutale 2 s après l'appel `close()` | OkHttpTranscriptionClient.kt:204-216 |
| Pong manquant côté client | Coupure (échec de socket) | [OkHttp] |
| Processus tué ou réseau perdu | Aucune trame | plan:222 |

- Les raisons de fermeture envoyées par le client sont tronquées à **41 caractères** (OkHttpTranscriptionClient.kt:131, :153).
- Le client **enregistre** le code d'une fermeture serveur (`ConnectionLost(code)`, visible dans logcat, §9.4) mais ne l'affiche **jamais**. La raison est ignorée. Une fermeture sans `error` fatale préalable s'affiche "Connection lost" (RecordingSession.kt:278-279, :325-327, :388, :675-679, RecordingScreen.kt:604-613).
- La bibliothèque répond automatiquement aux pings envoyés par le serveur [OkHttp]. Le serveur peut donc pinger le client pour détecter une disparition.

### 4.9 Traitement des messages serveur

**Règles communes** (ProtocolCodec.kt:69-112, RecordingSession.kt:224-229, OkHttpTranscriptionClient.kt:222-239) :

- **Format de la trame.**
  - La trame doit être un **objet JSON**, et `type` doit valoir exactement `ready`, `partial`, `final`, `error` ou `done` (en minuscules).
  - JSON invalide, `type` absent ou inconnu : la trame est **ignorée silencieusement**, sans erreur ni fermeture.
- **Typage des champs.** Aucune conversion de type :
  - `text` absent ou non-chaîne devient `""` : un `final` sans `text` est une transcription vide, pas une erreur ;
  - `sessionId` absent, `null` ou non-chaîne devient "absent". **`""` n'est pas absent** : c'est une chaîne, donc un identifiant différent.
- **`sessionId`.**
  - Un message dont le `sessionId` est présent **et différent** de celui du client est **ignoré, quel que soit son type**, erreurs fatales comprises. Un `sessionId` absent est accepté partout.
  - La comparaison est **exacte et sensible à la casse**. La montre envoie un UUID en minuscules avec tirets (`UUID.randomUUID().toString()`) : renvoyer la chaîne reçue octet pour octet, omettre la clé, ou envoyer `null`. Un UUID normalisé (majuscules, accolades, sans tirets) ou `""` (valeur zéro d'une struct typée, par exemple un `string` Go sans `omitempty`) fait ignorer **tous** les messages, `ready` et erreurs fatales compris (ProtocolCodec.kt:81, :109, RecordingSession.kt:51, :54, :224-229, RecordingSessionTest.kt:747-758).
  - Un serveur qui mettrait dans ce champ **son propre identifiant** verrait tous ses messages ignorés, et la session finirait en ready timeout.
- **Taille.** Une trame texte de plus de 1 000 000 unités UTF-16 (échappements compris) est ignorée. Si c'était le `final`, la session finit en "done without final" (ProtocolCodec.kt:59, :70, protocole:25-31).

**Traitement par état** (RecordingSession.kt:254-410) :

| Message | `Connecting` | `Recording` | `Finalizing` |
|---|---|---|---|
| `ready` (premier) | Accepté : envoi du tampon, passage en `Recording` | (déjà reçu) | Accepté si pas encore reçu (Stop pressé avant `ready`) : envoi du tampon puis `stop` |
| `ready` (doublon) | Ignoré | Ignoré | Ignoré |
| `partial` | Ignoré | **Remplace** le texte affiché | Remplace le texte affiché |
| `final` | Ignoré | Le premier est retenu **et déclenche l'arrêt** (dernières trames + `stop`) | Le premier est retenu, les suivants sont ignorés |
| `done` | Ignoré | Close 1000 `"done"` alors qu'aucun `stop` n'est parti. **Toujours** l'erreur "done without final" (un `final` reçu en `Recording` fait déjà passer en `Finalizing`) | Close 1000 `"done"`, fin. Succès si un `final` a été reçu, sinon erreur "done without final" |
| `error` fatale | Coupure, erreur affichée | Coupure, erreur affichée | Coupure, erreur affichée, **même si `final` a été reçu** : la transcription est perdue |
| `error` `too_long` non fatale | Ignorée | Déclenche l'arrêt | Ignorée |
| Autre `error` non fatale | Ignorée | Ignorée | Ignorée |
| Close serveur ou coupure réseau (après l'ouverture de la socket) | "Connection lost" | "Connection lost" (dernier `partial` conservé) | **Succès si `final` reçu**, sinon "Connection lost" |

En `Finalizing` après un Stop pressé avant `ready`, `partial`, `final` et `done` sont acceptés **même avant `ready`**, alors qu'ils sont ignorés en `Connecting` (RecordingSession.kt:263, :353-370). `stop` n'est envoyé qu'après `ready` (RecordingSession.kt:600) : un `final` + `done` reçus avant `ready` terminent donc la session **avec succès sans qu'aucun audio ni `stop` soit parti**, et un `done` seul ferme en 1000 `"done"` avec l'erreur "done without final" (RecordingSession.kt:621-635). Seul ce cas avant `ready` n'est pas testé : les messages reçus après `ready` sur ce chemin le sont (RecordingSessionTest.kt:207-233, :237-258).

### 4.10 Limites côté client

| Limite | Valeur | Source |
|---|---|---|
| Trame texte serveur | 1 000 000 unités UTF-16 (au-delà : ignorée) | ProtocolCodec.kt:59 |
| `error.code` | 64 caractères (tronqué) | ProtocolCodec.kt:62 |
| `error.message` | 200 caractères (tronqué) | ProtocolCodec.kt:63 |
| Message d'échec de transport affiché | 200 caractères | OkHttpTranscriptionClient.kt:116-119 |
| Raison de fermeture envoyée | 41 caractères | OkHttpTranscriptionClient.kt:131 |
| File d'envoi OkHttp | 16 MiB (au-delà OkHttp ferme en 1001), jamais atteinte en pratique car la contre-pression coupe vers 2 s d'arriéré | [OkHttp], plan:1301 |

Aucune autre limite de taille sur les trames reçues.

### 4.11 Pas de reconnexion

- Une session appelle la connexion **une seule fois** (RecordingSession.kt:454).
- Tout échec ou toute coupure termine la session. "Retry" relance une **nouvelle** session, avec une nouvelle connexion et un nouveau `sessionId`.
- Le service ne redémarre pas après un arrêt forcé (RecordingService.kt:91), et rien n'est persisté (RecordingState.kt:132-133).
- Un changement de réseau en cours de session, par exemple Wi-Fi vers proxy Bluetooth à l'extinction de l'écran, n'est pas géré. Il se traduit au mieux par une contre-pression, au pire par une coupure (plan:1794).

---

## 5. Ce que voit l'utilisateur selon la réponse du serveur

La boîte d'échec affiche le titre "Recording failed", un **texte principal**, une **ligne de détail** facultative et le dernier `partial` reçu s'il n'est pas vide (RecordingScreen.kt:526-542, :604-613). L'interface est en anglais uniquement.

| Comportement du serveur | Erreur client | Texte principal (strings.xml) | Ligne de détail | Source |
|---|---|---|---|---|
| Upgrade refusé en **401** | `Unauthorized` | "Access token rejected (401). Check Settings." (:40) | aucune | OkHttpTranscriptionClient.kt:265 |
| Upgrade refusé avec un autre statut final (403, 404, 500…), après les redirections et relances d'OkHttp (§4.1) | `ConnectionFailed("HTTP 403")` | "Can't reach the server" (:41) | `HTTP 403` | OkHttpTranscriptionClient.kt:268, RecordingSession.kt:481-482 |
| Serveur injoignable, erreur DNS ou TLS, 407 sans proxy, 101 dont `Connection`, `Upgrade` ou `Sec-WebSocket-Accept` est invalide | `ConnectionFailed(msg)` | "Can't reach the server" (:41) | Message de l'exception (200 caractères max) | OkHttpTranscriptionClient.kt:264, :267 |
| 101 avec un `Sec-WebSocket-Extensions` invalide : le client ferme en 1010 sans envoyer `start` (§4.1) | `ConnectionLost(code)` ou `ReadyTimeout` | "Connection lost" (:46), ou "The server did not answer in time" (:42) si le serveur ignore le close | aucune | RecordingSession.kt:273-279, [OkHttp] |
| Pas de `ready` dans les 12 s, ou `sessionId` différent sur `ready` | `ReadyTimeout` | "The server did not answer in time" (:42) | aucune | RecordingSession.kt:273-276 |
| `error` fatale | `Server(code, message)` | "Server error: **<code>**" (:43) | **`message`** s'il n'est pas vide | RecordingScreen.kt:604-613, :643-649 |
| Close ou coupure après ouverture, sans `final` reçu (y compris pong manquant) | `ConnectionLost(code)` | "Connection lost" (:46) | aucune (code et raison **non affichés**) | RecordingSession.kt:278-282, :325-331, :649-658 |
| `done` sans `final` (ou `final` ignoré car trop gros), ou `done` en `Recording` | `ProtocolViolation("done without final")` | "Unexpected server response" (:47) | `done without final` | RecordingSession.kt:319, :630-632 |
| `final` reçu, puis `error` fatale avant `done` | `Server(code, message)` | "Server error: **<code>**" (:43) | `message`. La transcription est perdue : affichée en grisé seulement si le `final` est arrivé en `Finalizing` | RecordingSession.kt:309, :362-365, :372-373, :638-647, RecordingScreen.kt:533-535 |
| Ni `final` ni `done` dans les 10 s (+ arriéré estimé) après la mise en file de `stop` (§4.2) | `StopTimeout` | "No transcript received in time" (:45) | aucune | RecordingSession.kt:376-386 |
| Débit trop faible pour absorber l'audio | `NetworkTooSlow` | "Network too slow to stream audio" (:44) | aucune | RecordingSession.kt:540-550 |
| `final` reçu puis `done`, ou `final` puis fermeture ou timeout sans `done` | Succès | "You said" + transcription | — | RecordingSession.kt:376-389, :621-636 |
| `final` avec `text` vide | Succès | "You said" + "Nothing was recognised" (:26, :28) | — | RecordingScreen.kt:380-393 |
| `too_long` non fatale puis `final` + `done` | Succès | Transcription | — | RecordingSession.kt:315 |
| `error` non fatale autre que `too_long` | Rien | Rien | — | RecordingSession.kt:260-261, :316, :372-373 |
| Aucun (erreur de capture sur la montre en `Connecting` ou `Recording`). Le serveur reçoit `cancel` + close 1000 `"microphone error"`, ou une coupure brutale si `start` n'est pas parti | `MicrophoneUnavailable` ou `PermissionDenied` | "Microphone unavailable" (:38) ou "Microphone permission is required to record" (:37) | aucune (dernier `partial` affiché s'il existe) | RecordingSession.kt:289-293, :338-342, :727-734, RecordingScreen.kt:618-619, RecordingSessionTest.kt:761-769, :1002-1013 |
| Aucun (exception côté client, pas de faute serveur). Le serveur reçoit `cancel` + close 1000 `"internal error"`, ou une coupure brutale si `start` n'est pas parti. À ne pas confondre avec une `error` serveur de code `internal`, affichée "Server error: internal" | `ProtocolViolation("internal")` | "Unexpected server response" (:47) | `internal` | RecordingSession.kt:186-196, RecordingScreen.kt:605-613, :630, RecordingSessionTest.kt:807-821, :839-849 |

Erreurs purement locales, **sans aucune connexion** : `ForegroundNotAllowed` et `InvalidSettings(...)` (URL vide ou invalide, `ws://` en release, token ou langue invalides), ainsi que `PermissionDenied` et `MicrophoneUnavailable` quand le micro échoue **au démarrage** (RecordingSession.kt:418-439). En cours de session, ces deux dernières surviennent aussi avec une socket ouverte (ligne du tableau ci-dessus). S'y ajoute `Interrupted` quand le service est détruit en cours de session : le serveur reçoit alors close 1001 (strings.xml:37-39, :48, :57-61, RecordingService.kt:139-144).

Pour choisir les codes et les messages d'erreur :

- **Seul HTTP 401** produit le message "token rejeté". Un 403 s'affiche "Can't reach the server".
- **`code` est affiché dans le texte principal.** Préférez des codes courts et lisibles : `bad_format`, `unsupported_language`, etc.
- **`message` est la seule explication visible.** Rédigez une phrase courte et utile, en anglais comme le reste de l'interface, de 200 caractères au plus.
- **Une fermeture serveur sans `error` fatale préalable** n'affiche que "Connection lost". Envoyez une `error` **fatale** (`"fatal": true`, `sessionId` identique ou absent) avant de fermer : une `error` non fatale suivie d'une fermeture affiche encore "Connection lost". Exception : en `Finalizing` après `final`, une fermeture seule est un succès (RecordingSession.kt:224-229, :260-261, :278-282, :313-316, :325-331, :372-373, :649-658, ProtocolCodec.kt:98).
- **Après `final`**, n'envoyez que `done` (ou fermez). Jamais d'`error` fatale : la transcription serait perdue.

---

## 6. Checklist d'implémentation backend

Cette checklist découle du contrat (§3) et du comportement observé du client (§4). Légende :

- **MUST** : sinon la montre échoue ou le contrat est violé.
- **SHOULD** : fortement recommandé.
- **MAY** : facultatif, et toléré par le client.

### MUST

**Connexion**

- [ ] Endpoint WebSocket en HTTP/1.1 (`GET` + upgrade), au chemin configuré sur la montre (par défaut `/ws/audio`).
- [ ] Répondre 101 **directement à l'URL exacte** configurée, sans redirection : ni `ws` vers `wss`, ni ajout d'un `/` final, ni autre hôte. OkHttp suit les redirections en silence et supprime `Authorization` si le schéma, l'hôte ou le port change, d'où un 401 trompeur (§4.1).
- [ ] Tolérer un second `GET` d'upgrade identique après une réponse 408 ou 503 (relance automatique d'OkHttp, §4.1).
- [ ] En production, `wss://` en TLS 1.2 ou 1.3, avec un certificat chaîné à une CA **système** (publique) : la montre ne fait ni pinning ni ajout de CA, et ignore les CA installées par l'utilisateur (§4.1).
- [ ] Réponse 101 conforme :
  - `Connection: Upgrade`, en valeur unique ;
  - `Upgrade: websocket` ;
  - `Sec-WebSocket-Accept` correct.

  Vérifier qu'aucun reverse proxy n'ajoute `keep-alive` à `Connection`.
- [ ] `permessage-deflate` : soit ne pas le négocier, soit le négocier **sans** `client_max_window_bits`, avec un `server_max_window_bits` entre 8 et 15 et sans paramètre inconnu. Sinon le client accepte le 101 mais ferme aussitôt en 1010 sans jamais envoyer `start`, et la montre affiche "Connection lost" (§4.1).
- [ ] Token invalide : répondre **HTTP 401** à l'upgrade. Tout autre code s'affiche "Can't reach the server". Décider du traitement d'une requête **sans** en-tête `Authorization` (401, ou mode sans authentification) : la montre ne l'envoie pas quand son token est vide, ce qui est le défaut de **tous** les types de build, release compris, sauf surcharge à la compilation (§8.2 #17).
- [ ] Répondre aux pings par des pongs en moins de 15 s, y compris à travers les proxies et load balancers.

**Démarrage**

- [ ] Accepter un `start` avec `protocolVersion` `1`, `encoding` `pcm_s16le`, `channels` `1` et `sampleRate` `16000`. Ignorer les champs inconnus. Ne pas dépendre de l'ordre des clés.
- [ ] Gérer un `language` **absent** (le cas par défaut) avec une langue par défaut côté serveur.
- [ ] Faire en sorte que la montre reçoive `ready` **moins de 12 s après le début de sa connexion**, DNS, TCP, TLS et upgrade compris.
- [ ] Dans **tous** les messages, renvoyer exactement le `sessionId` reçu dans `start` (même chaîne, même casse), ou omettre le champ, ou envoyer `null`. Jamais un identifiant généré par le serveur, ni `""` (§4.9).
- [ ] Envoyer `maxDurationMs` sous forme d'entier JSON strictement positif. Sinon la montre applique 60 000.

**Audio**

- [ ] Accepter des trames binaires de **toute taille paire non nulle**, y compris une dernière trame plus courte et une trame tronquée à la limite. Ne pas supposer des trames fixes de 100 ms.
- [ ] Absorber la **rafale pré-`ready`** : jusqu'à 14 s d'audio (1 344 000 octets à 48 kHz) reçus d'un coup juste après `ready`. Dimensionner les timeouts de retard ou d'arriéré au-dessus (pour l'inactivité, voir §7.5).
- [ ] Lire la socket **en continu** : ne jamais suspendre la lecture 10 s ou plus tant que la montre peut encore envoyer, sinon ses écritures échouent (§4.2).

**Fin de session**

- [ ] Après `stop` : envoyer **exactement un `final`** (texte éventuellement vide), **puis** `done`, **le plus tôt possible** (viser quelques secondes), puis fermer en 1000. Les 10 s de la montre partent de la mise en file de `stop` plus une **estimation** de l'arriéré (file d'OkHttp au rythme temps réel, +16 s au plus). Le tampon noyau et la latence réseau n'y sont pas comptés : le délai réel après lecture de `stop` peut être bien inférieur à 10 s, surtout après une rafale ou sur le proxy Bluetooth (§4.2).
- [ ] Ne jamais envoyer `done` sans `final` pour une session réussie : la montre affiche une erreur.
- [ ] Après `final`, n'envoyer que `done` (ou fermer). Jamais d'`error` fatale : la montre afficherait une erreur et perdrait la transcription (§5).
- [ ] Garder chaque `partial` et `final` sous 1 000 000 caractères de JSON.
- [ ] Sur `cancel` : jeter la session, ne pas envoyer de `final`, ne rien conserver. Tolérer :
  - que le client ferme en 1000 **aussitôt après** `cancel`, avant la fermeture serveur ;
  - que `cancel` arrive **avant `ready`** ou **après `stop`**.
- [ ] Traiter une **déconnexion brutale** (coupure TCP sans trame close, ou close sans `stop` ni `cancel`) comme un `cancel` : aucune transcription conservée, ressources libérées. La doc ne l'exige que pour "network too slow" (protocole:159) : l'extension à toute déconnexion est une proposition de cette passation, à confirmer (§8.1 Q3).
- [ ] Tolérer :
  - que la trame close du client croise celle du serveur, après `done` ;
  - que le client réponde **1000 sans raison** à toute fermeture serveur.

**Erreurs**

- [ ] Envoyer une `error` **fatale** **avant** de fermer. Sinon (fermeture seule, ou `error` non fatale) l'utilisateur ne voit que "Connection lost".
- [ ] Après une `error` fatale, tolérer une coupure TCP sans trame close, ou un écho close 1000 à raison vide (ordre non déterministe, §4.7). Jeter les trames client qui arrivent encore ensuite (audio, `stop`, `cancel` + close 1000).
- [ ] Respecter les types : `type` en minuscules exactes, `code` et `message` en chaînes JSON, `fatal` en booléen JSON.

### SHOULD

- [ ] Accepter `48000` et `44100`, avec rééchantillonnage. Si 16 kHz échoue, la montre essaie **48000 avant 44100**. Sinon, renvoyer `bad_format` fatal : l'utilisateur voit "Server error: bad_format".
- [ ] Toujours inclure `fatal` et `code` explicitement. Défauts côté client : `fatal` vaut `code != "too_long"`, et un `code` absent devient `internal`, donc fatal.
- [ ] Choisir des `code` courts (64 caractères au plus) et des `message` lisibles en anglais (200 caractères au plus) : ils sont affichés.
- [ ] Envoyer `too_long` (non fatal) quand la limite est **dépassée**, c'est-à-dire avec `>` et non `>=` comme le mock. Accepter ensuite les dernières trames et le `stop`, puis répondre `final` + `done`.
- [ ] Compter l'audio du tampon pré-`ready` dans `maxDurationMs`, comme le fait le client. À confirmer, voir §8.1 Q1.
- [ ] Appliquer le timeout de `start` de 5 s : `error` `timeout` puis close 1008 (protocole:18).
- [ ] Valider `language`. La montre ne vérifie que la syntaxe `^[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*$`, sans normaliser la casse (SettingsRepository.kt:106, :138-140). Répondre `unsupported_language` fatal si besoin.
- [ ] Détecter la disparition d'un client, qui peut survenir sans aucune trame : pings serveur, ou timeout d'inactivité qui ne s'applique ni avant `ready` ni après `stop`, compte les pings comme activité et reste nettement au-dessus de 15 s (§7.5).
- [ ] Journaliser `sessionId` et `deviceId`. L'utilisateur peut lire le `deviceId` dans les réglages de la montre, ce qui aide au support.

### MAY

- [ ] Envoyer des `partial` à la cadence voulue. Chacun remplace le précédent, ce ne sont pas des deltas.
- [ ] Envoyer des `error` non fatales avec d'autres codes, comme avertissements. Le client les ignore sans rien afficher.
- [ ] Envoyer un `final` avant `stop`, par exemple quand le serveur détecte la fin de parole. Le client le retient, envoie ses dernières trames puis `stop`, et attend `done` (§4.9).
- [ ] Négocier `permessage-deflate` pour compresser les messages serveur → client. Le client ne compresse jamais les siens.
- [ ] Accorder un `maxDurationMs` supérieur à 60 000. Le client l'utilise tel quel, sans plafond (seul le wake lock du service est plafonné à 24 h + 40 s, §4.4), mais le `final` doit rester sous la limite de taille.
- [ ] Omettre `sessionId` dans les messages serveur. C'est accepté, même s'il vaut mieux le renvoyer.

---

## 7. Cas limites

### 7.1 Stop avant `ready`

```mermaid
sequenceDiagram
    participant U as Utilisateur
    participant W as Montre
    participant S as Backend
    U->>W: Record
    Note over W: micro ouvert, minuteur ready de 12 s armé
    W->>S: GET upgrade
    U->>W: Stop (écran Connecting)
    Note over W: micro arrêté, audio conservé en tampon, rien n'est envoyé
    S-->>W: 101
    W->>S: start (envoyé malgré le Stop)
    S-->>W: ready
    W->>S: rafale : toutes les trames tamponnées, la dernière éventuellement courte
    W->>S: stop
    Note over W: attente de done : 10 s + arriéré encore en file (max 26 s)
    S-->>W: final
    S-->>W: done
    W->>S: close 1000 "done"
    S-->>W: close 1000
```

- Le Stop peut survenir avant ou après le 101. Le comportement sur le réseau est le même (RecordingSession.kt:266-271, :466-475).
- Le minuteur de 12 s reste armé. Si `ready` n'arrive pas à temps, le client envoie `cancel` + close 1000 `"ready timeout"` (RecordingSession.kt:391-396).
- `maxDurationMs` s'applique aussi à la rafale : si elle suffit à atteindre la limite, l'envoi est tronqué (RecordingSession.kt:568).

### 7.2 Dépassement de `maxDurationMs` (`too_long`)

```mermaid
sequenceDiagram
    participant W as Montre
    participant S as Backend
    W->>S: start
    S-->>W: ready {"maxDurationMs": 5000}
    loop jusqu'à la limite
        W->>S: trames binaires
    end
    alt La montre atteint la limite en premier (cas normal)
        Note over W: sentBytes = maxBytes
        W->>S: dernière trame (tronquée)
        W->>S: stop
        opt Le serveur envoie quand même too_long (messages croisés)
            S-->>W: error too_long, fatal false
            Note over W: ignoré en Finalizing
        end
    else Le serveur envoie too_long en premier (comptage serveur différent)
        S-->>W: error too_long, fatal false
        Note over W: traité en Recording comme un Stop
        W->>S: trames restantes (jamais au-delà de maxBytes)
        W->>S: stop
    end
    S-->>W: final
    S-->>W: done
    W->>S: close 1000 "done"
    S-->>W: close 1000
```

- La montre s'arrête d'elle-même quand `sentBytes` atteint `maxBytes`, tampon pré-`ready` compris (RecordingSession.kt:499, :536).
- Si les trames cessent d'arriver, le filet de sécurité envoie `stop` `maxDurationMs` + 2 s après `ready` (RecordingSession.kt:577-581).
- Un serveur qui déclenche `too_long` sur `>=` (comme le mock, mock:116) l'enverra **à chaque** session qui atteint la limite. C'est sans effet, mais inutile.

### 7.3 Erreur fatale

```mermaid
sequenceDiagram
    participant W as Montre
    participant S as Backend
    W->>S: GET upgrade
    S-->>W: 101
    W->>S: start (sampleRate 48000)
    S-->>W: error {"code": "bad_format", "fatal": true}
    S-->>W: close 1008
    alt coupure par la montre avant tout écho
        Note over W: coupure TCP immédiate, sans cancel ni trame close
        Note over S: fermeture anormale, aucun close reçu
    else écho du close serveur mis en file avant la coupure
        W->>S: close 1000 (écho, raison vide)
        Note over W: puis coupure TCP (l'écho peut aussi être perdu)
    end
    Note over W: écran "Server error: bad_format" + message en détail
```

- Dès que la montre **traite** l'`error`, aucun `cancel` n'est envoyé et aucune autre trame ne part (RecordingSession.kt:638-647). Avant ce traitement, les événements déjà en file passent : le serveur peut encore recevoir de l'audio, `stop`, ou `cancel` + close 1000 `"cancel"`, même après son propre close. Il doit les jeter (RecordingSession.kt:61, :323, :333-336, :490-500).
- L'ordre entre les deux branches est **non déterministe**, et aucune n'est le cas normal. Le serveur doit accepter les deux (§4.7).
- Une `error` fatale portant un `sessionId` différent est ignorée. La session se termine alors par la fermeture du serveur et affiche "Connection lost" (RecordingSession.kt:224-229).

### 7.4 Réseau trop lent

```mermaid
sequenceDiagram
    participant W as Montre
    participant S as Backend
    S-->>W: ready
    loop streaming, le débit montant ne suit pas
        W--)S: trames binaires (arriéré croissant dans la file d'envoi)
    end
    Note over W: file supérieure à 2 s d'audio (plus la marge après le flush)
    Note over W: cancel et close 1000 "network too slow" mis en file DERRIÈRE l'arriéré
    Note over W: 2 s plus tard, coupure TCP brutale
    Note over S: ni stop ni cancel reçus : traiter comme un cancel, ne rien conserver
    Note over W: écran "Network too slow to stream audio"
```

- Le seuil est de 64 000 octets à 16 kHz, avec une marge dégressive juste après le flush pré-`ready`. Il n'est vérifié qu'en `Recording` (RecordingSession.kt:498, :540-550, :782-804).
- 16 kHz représente 256 kbit/s : c'est limite sur le proxy Bluetooth du téléphone (protocole:153).

### 7.5 Disparition du client

```mermaid
sequenceDiagram
    participant W as Montre
    participant S as Backend
    W->>S: trames binaires
    Note over W: processus tué, montre hors de portée, batterie vide
    Note over W,S: aucune trame close : fermeture TCP ou silence total selon la cause
    alt Le serveur pingue le client
        S--xW: ping sans pong
        Note over S: délai de pong dépassé : abandon, traiter comme un cancel
    else Pas de ping serveur
        Note over S: timeout d'inactivité (ni avant ready ni après stop, pings comptés, bien au-dessus de 15 s) : abandon, traiter comme un cancel
    end
```

- Un timeout d'inactivité doit :
  1. ne pas s'appliquer avant `ready` ni après `stop`, où un client sain n'envoie pas d'audio (le client attend `ready` jusqu'à 12 s, puis `done` jusqu'à 26 s) ;
  2. compter les pings comme activité et rester nettement au-dessus de 15 s, l'intervalle des pings du client ;
  3. tolérer un audio en retard sur un lien lent.

  La remarque sur la rafale pré-`ready` ne concerne que les timeouts de retard ou d'arriéré (Protocol.kt:20, OkHttpTranscriptionClient.kt:76, RecordingSession.kt:490-493, :502, :599-619, protocole:109, :158).

- Quand la montre est tuée, aucun code ne s'exécute et rien n'est envoyé (plan:222). Il n'y a pas de reprise : l'enregistrement suivant ouvre une nouvelle connexion avec un nouveau `sessionId`.
- Inversement, si le serveur ne répond pas au ping de la montre avant le ping suivant (15 s), la montre coupe la connexion. Elle affiche "Connection lost", ou la transcription si `final` était déjà reçu (Protocol.kt:20, RecordingSession.kt:649-658).

### 7.6 Annulation après `stop`

```mermaid
sequenceDiagram
    participant U as Utilisateur
    participant W as Montre
    participant S as Backend
    W->>S: stop
    Note over W: état Finalizing, bouton Cancel actif après 1 s
    S-->>W: partial (optionnel)
    U->>W: Cancel
    W->>S: cancel
    W->>S: close 1000 "cancel"
    Note over W: session terminée côté montre, aucun écran d'erreur
    S-->>W: final ou done éventuellement déjà en vol : ignorés
    Note over S: jeter la session, ne pas conserver la transcription
```

Sources : RecordingScreen.kt:69, :173-182, RecordingSession.kt:181, :400-403.

---

## 8. Questions ouvertes à trancher par le backend

### 8.1 Questions du plan (§7.2), toutes encore ouvertes

Rien dans le dépôt n'indique qu'une de ces questions ait reçu une réponse.

| # | Question | Comportement actuel du client | Source |
|---|---|---|---|
| Q1 | `maxDurationMs` compte-t-il l'audio tamponné avant `ready` ? | Oui : le client compte `sentBytes`, qui inclut le tampon pré-`ready` une fois envoyé. Le mock compte aussi tout l'audio reçu | plan:1850, RecordingSession.kt:536, :568, mock:115 |
| Q2 | Un `stop` envoyé après un `too_long` non fatal est-il accepté ? | Le client envoie `stop` après ses dernières trames. Le mock l'accepte et répond `final` + `done`. La doc exige `final` après `stop` (protocole:97), mais la ligne `too_long` (protocole:110) ne dit pas si cette règle s'applique encore. Confirmer que `final` + `done` attendent `stop` après `too_long` | plan:1851, RecordingSession.kt:315, mock:133-150, protocole:97, :110 |
| Q3 | Une coupure TCP sans `stop` ni `cancel` vaut-elle un `cancel`, sans transcription conservée ? | La doc ne l'exige que sur le chemin "network too slow" (protocole:159), où c'est ce qui se passe réellement. Cette passation recommande d'étendre la règle à toute déconnexion sans `stop` ni `cancel`, à confirmer. Le mock journalise une coupure brutale, sans WAV | plan:1852, protocole:159, mock:156-158 |
| Q4 | Un `final.text` vide est-il la bonne réponse pour du silence ? | Le client affiche "Nothing was recognised" | plan:1853, RecordingScreen.kt:380-393 |
| Q5 | Les fréquences 44,1 kHz et 48 kHz sont-elles vraiment acceptées ? | La doc dit "should". Le client peut envoyer 48000, qu'il essaie avant 44100. Le mock accepte les trois | plan:1854, protocole:50-51, Protocol.kt:14, mock:34 |
| Q6 | `fatal` est-il toujours présent dans `error` ? | S'il est absent, le client applique `code != "too_long"` | plan:1855, ProtocolCodec.kt:98 |
| Q7 | Taille maximale des messages et tolérance ping/pong des proxies placés devant le backend ? | Trames audio binaires de 2 à 9 600 octets (tailles paires). En général 3 200, 8 820 ou 9 600 octets ; la dernière trame et une trame tronquée à la limite sont plus courtes. Rafale jusqu'à 14 s d'audio juste après `ready`. Ping toutes les 15 s, coupure si le pong manque au ping suivant | plan:1856, Protocol.kt:20, :63, PcmFrameReader.kt:47-49, RecordingSession.kt:450, :523-529, OkHttpTranscriptionClient.kt:121-125 |

### 8.2 Écarts entre la doc et le code qui demandent une décision

Dans tous les cas, la montre fait aujourd'hui ce que décrit la colonne "Code".

| # | Sujet | Doc v1 | Code (montre) | Décision ou amendement proposé |
|---|---|---|---|---|
| 1 | Fermeture après `cancel` | Le serveur ferme en 1000 (protocole:76) | Le client envoie `cancel` puis ferme **lui-même** en 1000 immédiatement, sans attendre (RecordingSession.kt:661-669) | Accepter une fermeture venant des deux côtés, et amender la doc |
| 2 | Cas d'envoi de `cancel` | Abandon utilisateur, ou échec local comme un réseau lent (protocole:75) | Aussi sur ready timeout, débordement pré-`ready`, erreur micro, erreur interne et destruction du service (avant 1001), après `stop` ou avant `ready`. Jamais avant `start` ni après une erreur fatale : coupure brutale dans ces cas, sauf destruction du service, qui tente quand même close 1001 `"service destroyed"` sans `cancel` (ou coupure au bout de 2 s) (§4.6, RecordingSession.kt:161-168) | Confirmer que `cancel` est géré dans tous les états, et amender la doc |
| 3 | Fermeture après `done` | Le serveur ferme en 1000 (protocole:120) | Le client ferme aussi en 1000 `"done"` dès réception, donc les trames close se croisent (RecordingSession.kt:624) | Accepter, et amender la doc |
| 4 | Codes de fermeture | 1000 seulement après `done`, après `cancel` ou sur le timeout de `done` (protocole:126) | 1000 aussi pour ready timeout, erreur micro, réseau lent et erreur interne, ainsi qu'en écho à **toute** fermeture serveur, 1008 et 1011 compris (RecordingSession.kt:665, OkHttpTranscriptionClient.kt:247) | Accepter, et amender le §3 de la doc |
| 5 | Après une erreur fatale | Le serveur ferme, le client n'envoie plus rien (protocole:114) | Coupure TCP sans trame close, ou écho 1000 puis coupure : ordre non déterministe (§4.7) | Le serveur tolère une fermeture anormale. Décider si l'écho est acceptable ou si le client doit changer |
| 6 | `fatal` ou `code` absents | Non spécifié (protocole:103-111) | `fatal` vaut `code != "too_long"`. Un `code` absent devient `internal`, donc fatal (ProtocolCodec.kt:93, :98) | Rendre `fatal` et `code` obligatoires, ou entériner ces défauts (Q6) |
| 7 | Défaut de `maxDurationMs` | 60000 "si omis" (protocole:85) | 60000 aussi pour `null`, une valeur ≤ 0 ou non numérique. Décimales tronquées, aucun plafond (ProtocolCodec.kt:85, RecordingSession.kt:557-559) | Exiger un "entier > 0", ou documenter le défaut élargi |
| 8 | `sessionId` dans les messages serveur | "Peut être absent" seulement sur un `error` précédant `start` (protocole:113). L'écho n'est qu'implicite dans les exemples | Absence acceptée sur tous les types. Un `sessionId` différent fait ignorer le message, même fatal (RecordingSession.kt:224-229) | Spécifier "écho exact ou absent, jamais un identifiant serveur" |
| 9 | Trames audio vides | "Toute taille paire" inclut 0 (protocole:57) | Le client n'envoie jamais 0 octet. Le mock rejette 0 comme `bad_format` fatal (OkHttpTranscriptionClient.kt:121-125, mock:107-111) | Amender en "taille paire non nulle" |
| 10 | Ordre de `final` | Exactement un, après `stop` (protocole:93-97) | Un `final` avant `stop` est accepté, et le client envoie alors `stop`. Un `final` sans `done`, suivi d'une fermeture ou du timeout, compte comme un succès. Un `final` avant `ready` est ignoré en `Connecting`, mais accepté en `Finalizing` (Stop pressé avant `ready`), où un `done` avant `ready` termine aussi la session sans audio ni `stop` (RecordingSession.kt:263, :308-311, :353-374, :376-389, :621-636) | Décider si le serveur peut émettre `final` avant `stop`, et si `done` doit attendre `stop` |
| 11 | `too_long` | Le serveur n'accepte plus d'audio et envoie `final` + `done` (protocole:110) | En `Recording`, le client envoie ses dernières trames puis `stop`. En `Connecting` et `Finalizing`, `too_long` est ignoré (RecordingSession.kt:260-261, :315, :372-373) | Préciser si `final` + `done` suivent `too_long` immédiatement ou après `stop` (Q2). Déclencher sur `>` |
| 12 | Compression | Non mentionnée | `permessage-deflate` est proposé à chaque upgrade, le client ne compresse jamais, et la réponse est soumise à des contraintes (§4.1) | Décider d'accepter ou de refuser, et documenter |
| 13 | Tolérance ping/pong | "Le serveur doit répondre aux pongs", sans délai (protocole:17) | Pong attendu avant le ping suivant (15 s), sinon coupure [OkHttp] | Documenter les 15 s et vérifier les proxies (Q7) |
| 14 | Délai de `ready` | Non spécifié | 12 s depuis le début de la connexion (Protocol.kt:41) | Documenter comme contrainte serveur |
| 15 | Ordre des fréquences | "44100 ou 48000" (protocole:50) | 16000, puis 48000, puis 44100 (Protocol.kt:14) | Confirmer les fréquences acceptées (Q5) et amender l'ordre |
| 16 | `language` | Exemple avec `"fr-FR"` (protocole:44) | Absent par défaut (SettingsRepository.kt:20, :26, ProtocolCodec.kt:31) | Définir la langue par défaut du serveur |
| 17 | En-tête `Authorization` | Toujours présent (protocole:14) | Omis si le token est vide, ce qui est le défaut de tous les types de build, release compris, sauf surcharge à la compilation (OkHttpTranscriptionClient.kt:37-39, build.gradle.kts:27-39, :41-54) | Décider : 401 systématique sans en-tête, ou mode sans authentification en dev |

Deux écarts sont purement informatifs et ne demandent pas de décision :

- **Contre-pression.** La doc dit "plus de ~2 s en attente" (protocole:154). Le code applique un seuil strict avec une marge dégressive après le flush. Il mesure la file d'OkHttp et non le tampon noyau, donc il se déclenche plus tard que 2 s de retard réseau réel (RecordingSession.kt:782-804, plan:1796).
- **Chemin.** Le client n'impose pas `/ws/audio`.

---

## 9. Tester le backend avec la montre

### 9.1 Le mock backend, implémentation de référence

[`tools/mock-backend/mock_backend.py`](../tools/mock-backend/mock_backend.py) implémente le protocole v1 en Python, sans transcription. Le texte du `final` indique la quantité d'audio reçue, et chaque session menée à `stop` est enregistrée en WAV (mock:1-4).

Installation et lancement, depuis la racine du dépôt (mock:6-11) :

```sh
# une seule fois
python3 -m venv tools/mock-backend/.venv
tools/mock-backend/.venv/bin/pip install websockets

# lancement
tools/mock-backend/.venv/bin/python tools/mock-backend/mock_backend.py [options]
# -> Mock VocalHome backend on ws://0.0.0.0:8080/ws/audio
```

- Le script utilise l'API `websockets.asyncio.server` (mock:30). La version n'est pas épinglée : le mock a été testé avec websockets 17.1 sous Python 3.14.
- `.venv/` et `recordings/` sont ignorés par git.

| Option | Défaut | Effet | Source |
|---|---|---|---|
| `--host` | `0.0.0.0` | Adresse d'écoute | mock:176 |
| `--port` | `8080` | Port d'écoute | mock:177 |
| `--path` | `/ws/audio` | Tout autre chemin reçoit HTTP 404 (query string ignorée) | mock:178, :187-188 |
| `--token` | `""` (pas d'auth) | Exige l'en-tête exact `Authorization: Bearer <token>`, sinon HTTP 401 | mock:179, :189-191 |
| `--max-duration-ms` | `60000` | Valeur envoyée dans `ready`, et limite appliquée | mock:180, :93, :98 |
| `--ready-delay` | `0.0` (secondes) | Attente avant `ready`, pour presser Stop pendant "Connecting…" | mock:181, :90-92 |
| `--no-final` | désactivé | Ne répond jamais à `stop` : la montre doit tomber en stop timeout | mock:182, :139-141 |
| `--fatal CODE` | `""` | Répond à `start` par une erreur fatale `CODE` (message `"forced by --fatal"`), puis close 1011 pour `transcription_failed` et `internal`, 1008 sinon | mock:183, :84-88 |

Comportement du mock :

| Étape | Comportement | Source |
|---|---|---|
| Upgrade | Chemin puis token vérifiés, taille de message illimitée | mock:186-194 |
| Premier message | Doit arriver sous 5 s. Sinon `error` `timeout` (sans `sessionId`) puis close 1008 `"no start"`. Un premier message qui n'est pas un `start` texte donne `bad_format` puis close 1008 | mock:50-65 |
| Validation de `start` | `protocolVersion` ≠ 1 donne `unsupported_version` + 1008. Un format autre que `pcm_s16le`, 1 canal et 16000/44100/48000 donne `bad_format` + 1008 | mock:76-83 |
| `ready` | Après `--ready-delay`, avec `maxDurationMs` = `--max-duration-ms` | mock:90-93 |
| Audio | Une trame vide ou impaire donne `bad_format` fatal + 1008. L'audio s'accumule jusqu'à la limite. `too_long` (non fatal) est envoyé une fois, puis l'audio suivant est jeté | mock:106-120 |
| `partial` | Un par seconde d'audio **reçue** (texte `[mock] N s audio`), donc une rafale pendant le flush pré-`ready` | mock:121-128 |
| `stop` | WAV enregistré, puis `final` (`[mock] X s d'audio reçues à R Hz`), `done` et close 1000. Avec `--no-final`, seul le WAV est enregistré | mock:133-150 |
| `cancel` | Close 1000, sans `final` ni WAV | mock:151-154 |
| Coupure du client | Coupure brutale (sans trame close, ou code autre que 1000/1001) : journalisée, sans WAV. Fermeture propre en 1000 ou 1001 des deux côtés, par exemple le close 1000 `"stop timeout"` de la montre sous `--no-final` : fin silencieuse, aucune ligne de journal | mock:105, :141, :156-158, `.venv/.../websockets/asyncio/connection.py:235-239`, `protocol.py:237-245`, `frames.py:107-111` |

- **Fichiers WAV.** Ils vont toujours dans `tools/mock-backend/recordings/`, quel que soit le répertoire courant (le docstring dit `./recordings`). Nom : `YYYYMMDD-HHMMSS-<8 premiers caractères du sessionId>.wav`. Format : mono, 16 bits, à la fréquence annoncée dans `start` (mock:3-4, :42, :163-171).
- **Journal.** Format `HH:MM:SS.mmm [ip:port sessionId8] message` (mock:37-38, :68).
- **Paramètres de la bibliothèque `websockets` 17.1, non modifiés par le script** : ping serveur toutes les 20 s avec un timeout de 20 s, et `permessage-deflate` accepté (`.venv/.../websockets/asyncio/server.py:494`, `:512-517`).

**Écarts du mock à ne pas reproduire** dans le vrai backend :

- `too_long` se déclenche sur `>=` : toute session qui atteint la limite en reçoit un (mock:116).
- Un JSON invalide lève une exception, et la bibliothèque ferme en 1011 **sans** `error`, au lieu de `bad_format` + 1008 (mock:60, :131).
- Un `sessionId` absent est remplacé par `"?"`, qui est renvoyé tel quel : la vraie montre ignorerait ces messages (mock:67).
- L'envoi de `ready` est hors du `try`. Si le client ferme pendant `--ready-delay` (ready timeout de 12 s de la montre avec `--ready-delay 13`, ou Cancel pendant `--ready-delay 3`), cet envoi lève une exception et le mock journalise une trace `connection handler failed`. C'est attendu et sans effet : un vrai backend jetterait simplement la session (mock:90-93, :104, `.venv/.../websockets/asyncio/server.py:746-750`, RecordingSession.kt:273-276, :661-665).
- Fonctions absentes du mock :
  - aucun timeout d'inactivité après `ready` ;
  - aucune détection d'audio avant `ready` ou après `stop` ;
  - `language` n'est pas validé et `unsupported_language` n'est jamais renvoyé ;
  - `transcription_failed` et `internal` ne sont disponibles que via `--fatal`.

### 9.2 Pointer la montre vers un backend

**1. Via `adb reverse` (build debug, valeur par défaut).** La montre vise `ws://127.0.0.1:8080/ws/audio`, à condition que l'APK ait été compilé sans surcharge de `vocalhome.wsUrl` et qu'aucune URL n'ait été enregistrée sur la montre. Vérifiez l'URL dans l'écran Settings avant de compter sur `adb reverse` (build.gradle.kts:15, :37, SettingsRepository.kt:62-69). Sur un émulateur comme sur une vraie montre connectée à adb, `127.0.0.1` atteint alors le port 8080 du poste de dev (build.gradle.kts:35-37) :

```sh
adb reverse tcp:8080 tcp:8080
# avec plusieurs appareils adb (par exemple téléphone + montre) :
adb -s <serial-montre> reverse tcp:8080 tcp:8080
```

- À relancer après chaque reconnexion adb ou redémarrage.
- Ce montage court-circuite le Wi-Fi, le LTE, le proxy Bluetooth et, en `ws://`, TLS. Il n'exerce ni la contre-pression, ni les changements de réseau, ni la vérification des certificats. Testez au moins une fois sur un vrai réseau en `wss://` avant la mise en production (OkHttpTranscriptionClient.kt:70-81, RecordingSession.kt:540-550).

**2. Via les valeurs de build.** Deux façons, sans rien committer :

- dans le `local.properties` à la racine du dépôt (ignoré par git) :

  ```properties
  vocalhome.wsUrl=ws://<ip-du-poste>:8080/ws/audio
  vocalhome.wsToken=<token>
  ```
- en propriété de projet Gradle : `-Pvocalhome.wsUrl=…` et `-Pvocalhome.wsToken=…` en ligne de commande, ou les mêmes clés dans `gradle.properties` (projet ou `~/.gradle/`), ou des variables d'environnement `ORG_GRADLE_PROJECT_<clé>`. Toutes sont prioritaires sur `local.properties` : le script lit `findProperty(key)`, que Gradle résout sur toutes ces sources (build.gradle.kts:8-17). Aucun des deux `gradle.properties` ne définit ces clés aujourd'hui.

Les valeurs sont figées dans `BuildConfig` : il faut **recompiler et réinstaller**. Le mock écoute sur `0.0.0.0`, donc une IP du réseau local fonctionne aussi.

**3. Via l'écran de réglages de la montre.**

- Accès : bouton "Settings" sur l'écran d'accueil, après un résultat ou un échec, et bouton principal de la boîte d'échec pour les erreurs d'auth, de réglages et de connexion (RecordingScreen.kt:366-372, :450-462, :586-589).
- Champs : "Server URL", "Access token" (masqué), "Language (blank = server default)", "Device ID" (lecture seule).
- "Save" n'est actif que si les valeurs sont valides. "Reset to defaults" revient aux valeurs de build (SettingsScreen.kt:94, :111, :134-216).

**Priorité des valeurs** (SettingsRepository.kt:62-87) :

1. Valeurs enregistrées sur la montre via "Save". Les trois clés (URL, token, langue) sont écrites ensemble.
2. Sinon, valeurs de build, dans cet ordre : propriété de projet Gradle (`-P`, `gradle.properties`, `~/.gradle/gradle.properties`, variables `ORG_GRADLE_PROJECT_`), puis `local.properties`, puis les défauts (`ws://127.0.0.1:8080/ws/audio` et token vide).

**Piège** : après un seul "Save", même pour changer uniquement la langue, une modification de `local.properties` n'a plus d'effet. Il faut faire "Reset to defaults" ou effacer les données de l'app. Les réglages sont lus au début de chaque enregistrement (RecordingService.kt:139-145).

**Validation**, à l'enregistrement et au début de chaque session (SettingsRepository.kt:120-142) :

- l'URL est non vide, en `ws:` ou `wss:`, et analysable ;
- le token ne contient que des caractères 0x20 à 0x7E ;
- la langue respecte la syntaxe BCP-47 simplifiée.

Un chemin erroné (par exemple `/ws/audi`) passe la validation, mais le mock répond HTTP 404 : la montre affiche "Can't reach the server" avec le détail `HTTP 404`.

**Builds release.**

- `wss://` est obligatoire. `ws://` est refusé par la validation ("This build requires a wss:// URL") et le trafic en clair est désactivé dans le manifeste (SettingsRepository.kt:134, build.gradle.kts:42-47).
- À corriger côté app, sans impact backend : la valeur par défaut `ws://127.0.0.1:8080/ws/audio` est aussi celle des builds release (définie dans `defaultConfig`, build.gradle.kts:27-39). Un build release ne peut donc pas enregistrer tant qu'une URL `wss://` n'a pas été saisie sur la montre ou fixée à la compilation (`vocalhome.wsUrl=wss://…` via `-P` ou `local.properties`, build.gradle.kts:14-17).

### 9.3 Scénarios de test avec le mock

| Lancement du mock | Action sur la montre | Résultat attendu sur la montre |
|---|---|---|
| (défaut) | Record, parler, Stop | "You said" + `[mock] X s d'audio reçues à 16000 Hz`. WAV dans `tools/mock-backend/recordings/` |
| `--token SECRET`, montre sans token | Record | "Access token rejected (401). Check Settings." |
| `--path /autre` | Record | "Can't reach the server", détail `HTTP 404` |
| `--ready-delay 3` | Record, puis Stop pendant "Connecting…" | Transcription reçue quand même (chemin du §7.1) |
| `--ready-delay 13` | Record | "The server did not answer in time" : le délai de 12 s est dépassé, déduit de Protocol.kt:41. Le journal du mock montre alors une trace `connection handler failed`, attendue (§9.1) |
| `--max-duration-ms 5000` | Record, parler plus de 5 s | Arrêt automatique après 5 s d'audio envoyé, tampon pré-`ready` compris. Le mock envoie aussi `too_long`, que la montre ignore |
| `--no-final` | Record, Stop | "No transcript received in time" après 10 s, plus l'arriéré éventuel |
| `--fatal bad_format` | Record | "Server error: bad_format", détail `forced by --fatal` |
| Arrêt du mock pendant l'enregistrement | — | "Connection lost" |

### 9.4 Logs utiles (logcat)

```sh
adb logcat -s RecordingService AudioRecordCapture
# avec plusieurs appareils adb :
adb -s <serial-montre> logcat -s RecordingService AudioRecordCapture
```

- `RecordingService` : journaux de la session **et** du transport WebSocket (RecordingService.kt:175, :179, :260).
- `AudioRecordCapture` : choix de la fréquence et de la source audio (AudioRecordCapture.kt:60, :171).

Le `sessionId` complet apparaît dans chaque ligne de session, ce qui permet de corréler avec les journaux du serveur.

| Message | Signification | Source |
|---|---|---|
| `capturing at <rate> Hz from source <source>` | Fréquence et source audio retenues | AudioRecordCapture.kt:60 |
| `session <id>: capturing at <rate> Hz, connecting` | Début de la connexion | RecordingSession.kt:452 |
| `session <id>: connection failed before opening: <failure>` | Échec avant ouverture (401, statut HTTP, réseau) | RecordingSession.kt:478 |
| `socket failure: <msg> (<Exception>, HTTP <code>)` | Échec au niveau transport, y compris un pong manquant | OkHttpTranscriptionClient.kt:270 |
| `session <id>: ready, maxDurationMs=<n>, flushed <n> bytes (captured <n>)` | `ready` traité, et taille de la rafale pré-`ready` | RecordingSession.kt:572-575 |
| `session <id>: dropped Message(<Type>) for session <autre>` | `sessionId` serveur différent | RecordingSession.kt:226 |
| `session <id>: ignored Message(<Type>) in <État>` | Message ignoré dans cet état | RecordingSession.kt:715-720 |
| `ignored undecodable text frame (<n> chars)` | JSON invalide, `type` absent ou inconnu, ou trame trop grosse | OkHttpTranscriptionClient.kt:231 |
| `ignored inbound binary frame (<n> bytes)` | Trame binaire envoyée par le serveur | OkHttpTranscriptionClient.kt:238 |
| `session <id>: fatal server error <code>: <message>` | `error` fatale reçue | RecordingSession.kt:639 |
| `session <id>: <n> bytes queued, network too slow` | Contre-pression déclenchée | RecordingSession.kt:544 |
| `close grace of 2000 ms elapsed: cancelling socket` | Coupure brutale après un close resté sans réponse | OkHttpTranscriptionClient.kt:209 |
| `session <id>: -> <État> <erreur> (captured=<n>, sent=<n>)` | Fin de session, avec les octets capturés et envoyés. Après une fermeture serveur, `<erreur>` contient son code, par exemple `ConnectionLost(code=1008)` | RecordingSession.kt:675-679, RecordingState.kt:50 |

---

## 10. Références

Les chemins Kotlin sont relatifs à `wear/src/main/java/com/aprouxdev/vocalhome/`.

| Fichier | Rôle |
|---|---|
| [`docs/websocket-protocol.md`](websocket-protocol.md) | Contrat WebSocket v1, source de vérité du contrat |
| [`docs/wear-implementation-plan.md`](wear-implementation-plan.md) | Plan de conception. Les amendements A1 à A25 du §8 prévalent sur les sections antérieures. §7.2 : questions pour le backend. Le code fait foi |
| [`tools/mock-backend/mock_backend.py`](../tools/mock-backend/mock_backend.py) | Mock backend exécutable (implémentation de référence) |
| [`wear/build.gradle.kts`](../wear/build.gradle.kts) | URL et token par défaut (`vocalhome.wsUrl`, `vocalhome.wsToken`), trafic en clair selon le type de build |
| [`wear/src/main/AndroidManifest.xml`](../wear/src/main/AndroidManifest.xml) | Service de premier plan `microphone`, trafic en clair, exclusion des sauvegardes |
| [`net/Protocol.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/net/Protocol.kt) | Constantes du protocole (délais, tailles, fréquences) et modèle des messages |
| [`net/ProtocolCodec.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/net/ProtocolCodec.kt) | Encodage et décodage JSON, valeurs par défaut, limites |
| [`net/OkHttpTranscriptionClient.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/net/OkHttpTranscriptionClient.kt) | Transport WebSocket : en-têtes, timeouts, fermetures, grâce de 2 s |
| [`recording/RecordingSession.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingSession.kt) | Machine à états d'une session : `start`, audio, `stop`, `cancel`, timeouts, contre-pression |
| [`recording/RecordingState.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingState.kt) | États et erreurs (`RecordingError`) |
| [`recording/RecordingCommands.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/recording/RecordingCommands.kt) | Commandes start, stop et cancel |
| [`audio/AudioRecordCapture.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/audio/AudioRecordCapture.kt) | Capture micro : fréquences et sources essayées |
| [`audio/PcmFrameReader.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/audio/PcmFrameReader.kt) | Découpage en trames, dernière trame |
| [`settings/SettingsRepository.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/settings/SettingsRepository.kt) | Réglages, validation, `deviceId` |
| [`service/RecordingService.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/service/RecordingService.kt) | Service de premier plan, cycle de vie, tag logcat |
| [`presentation/RecordingScreen.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/presentation/RecordingScreen.kt) | Écrans, correspondance entre erreurs et textes affichés |
| [`presentation/SettingsScreen.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/presentation/SettingsScreen.kt) | Écran de réglages |
| [`presentation/MainActivity.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/presentation/MainActivity.kt) | Point d'entrée, démarrage depuis la Tile et la Complication |
| [`tile/MainTileService.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/tile/MainTileService.kt), [`complication/MainComplicationService.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/complication/MainComplicationService.kt), [`shortcut/Shortcuts.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/shortcut/Shortcuts.kt), [`service/RecordingNotifications.kt`](../wear/src/main/java/com/aprouxdev/vocalhome/service/RecordingNotifications.kt) | Déclencheurs : Tile, Complication, notification |
| [`wear/src/main/res/values/strings.xml`](../wear/src/main/res/values/strings.xml) | Textes affichés (anglais) |
| [`wear/src/test/java/com/aprouxdev/vocalhome/`](../wear/src/test/java/com/aprouxdev/vocalhome/) | Tests unitaires : `audio/PcmFrameReaderTest.kt`, `net/OkHttpTranscriptionClientTest.kt`, `net/ProtocolCodecTest.kt`, `recording/RecordingSessionTest.kt`, `recording/RecordingStateHolderTest.kt`, `recording/Fakes.kt` (doublures de test), `service/RecordingWakeLockTimeoutTest.kt` (plafond du wake lock pour un grand `maxDurationMs`), `settings/SettingsValidationTest.kt`, `shortcut/ShortcutsLaunchActionTest.kt` |
