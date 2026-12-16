# AfterDark v147: client réseau Tor embarqué (prototype)

**Source** : archive Cloudstream-main(24).zip fournie. Seul `AfterDark/` a été modifié.

## Fonctionnement

- La résolution des domaines (registres et KeepLink) reste inchangée.
- Le transport HTTPS direct est tenté en premier, comme avant.
- Si un candidat GoStrm explicitement publié reçoit **HTTP 403**, le plugin démarre **Orchid**, client Tor écrit en Java pur, récupère les informations des relais et construit ses circuits, **sans Tor Browser, Orbot, proxy public, VPN ou infrastructure externe**.
- Le contenu GoStrm est retenté via le circuit Tor. Si le serveur renvoie `200` avec le type attendu, les requêtes GoStrm ultérieures (y compris les API vidéo) restent sur le même transport Tor. TMDB, GitHub, le registre et les domaines d'hébergeurs de vidéos restent en direct.
- Les DNS de GoStrm sont résolus **par le relais de sortie Tor**, grâce à `OrchidSocketFactory.unresolvedAddress()` et au socket factory dédié d'OkHttp. L'authentification TLS et la validation de nom d'hôte restent celles d'OkHttp.
- La première connexion Tor peut prendre plusieurs dizaines de secondes, voire dépasser 150 secondes : l'extension signale alors l'échec et propose de réessayer. Elle conserve le bootstrap en cours pour un éventuel essai ultérieur.
- La stricte validation du domaine et de son HTML / API JSON reste obligatoire avant d'afficher TMDB.

## Compilation / dépendances

Le module AfterDark charge `org.mhatta:orchid:3.3.0` depuis Maven Central et inclut les classes Java dans les fichiers DEX de la `.cs3` (comme il le faisait déjà pour androidx.webkit), via la tâche `unpackEmbeddedTor`. L'extension réutilise OkHttp depuis l'application CloudStream, sans empaqueter de deuxième client.

Commandes CI habituelles : `./gradlew :AfterDark:make` ou Gradle Actions existants. **La compilation Android et un test sur Android réel ne sont pas réalisables dans cet environnement (Android SDK / Gradle absents) : ce prototype doit être compilé et validé par GitHub Actions avant publication.**

## Limitations

- Tor est *embarqué dans le processus CloudStream* : pas de service externe, pas de serveur, mais il consomme de la mémoire, du CPU et une connexion réseau sur chaque appareil.
- Les blocages Cloudflare peuvent aussi bloquer certaines sorties Tor. Le fallback est donc best-effort et ne garantit pas de résultat à chaque réseau / appareil.
- Orchid est un client Tor distinct de celui intégré à Tor Browser : son empreinte réseau et ses protections de navigation ne sont pas identiques.
- Les contenus des hébergeurs vidéo ne passent pas par Tor : la bascule est limitée au domaine GoStrm validé.
- Licences : Orchid BSD-3-Clause, voir https://github.com/mhatta/Orchid ; conserver ses avis de licence lors de la redistribution.
