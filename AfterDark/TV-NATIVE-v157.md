# AfterDark v157 : voie TV native, expérimentale

## Ce qui est mis en œuvre

- Accueil, recherche et fiches TMDB accessibles sans vérification de l'origine GoStrm. Un refus Cloudflare du site ne casse donc plus le catalogue TMDB.
- Client HTTPS indépendant ciblant `https://api.gstrm.mom`, d'après l'APK fourni par l'utilisateur. Aucune WebView, Tor, serveur externe ni OAuth.
- Tentative d'enregistrement **de cet appareil** via `POST /library/devices/challenge` puis `POST /library/devices`, lorsque l'AndroidKeyStore avec attestation est disponible. La clé privée est générée sur l'appareil, non exportable. Aucune clé ni identité secrète de l'APK officiel n'est réutilisée.
- Signature du chemin et du contenu de requête par `SHA256withECDSA`, horodatage et nonce aléatoire, avec les en-têtes `X-Device-*` lorsque le serveur a bien enregistré l'appareil.
- Essai de lecture avec `GET /play?type=...&tmdb=...&title=...&delivery=direct...`, réponse NDJSON et extracteurs/sous-titres AfterDark existants si le serveur renvoie des sources exploitables.
- En cas d'échec de cette voie TV, conserve la voie GoStrm classique, mais **sans** Tor ni navigateur, et affiche séparément les causes d'échec.
- Les requêtes vers l'API TV **et** le transport HTTPS historique GoStrm utilisent la chaîne User-Agent relevée dans l'APK sur `/api/stream` et `/api/v2/stream` : Chrome 147 macOS. Ceci ne prouve pas que toutes les routes officielles, notamment `/play`, utilisent exactement ce même User-Agent ; la syntaxe Android `UrlRequest.Callback` reste corrigée.
- À chaque `AfterDarkPlugin.load`, l'identifiant de l'enregistrement de la version précédente est effacé, l'identifiant de session en mémoire est réinitialisé et l'ancienne clé AndroidKeyStore est supprimée. Une nouvelle clé liée au défi du serveur n'est créée qu'au premier essai d'enregistrement de cette session ; elle n'est jamais réutilisée lors du chargement suivant. L'identifiant renvoyé est gardé en RAM pour la seule session courante.

## Limitation majeure

L'APK officiel, tel qu'analysé statiquement, joint un `Authorization: Bearer ...` aux appels `/play` et `/library/connect/streams`. Ce jeton vient d'un contexte OAuth. **Il n'est pas disponible sans connexion** et nous n'en inventons pas un. L'enregistrement de l'appareil n'en tient pas lieu. Si l'API impose un compte ou refuse l'attestation propre à CloudStream, `/play` donnera 401 ou 403 : cette version ne peut donc pas promettre la lecture d'épisodes.

Le serveur peut également conditionner l'enregistrement à l'identité signée de son APK, ou à des capacités d'attestation absentes sur certains Android/émulateurs. CS3D Windows n'a généralement pas AndroidKeyStore. Dans ce cas, le client essaye uniquement l'accès anonyme sans signature puis signale le refus, sans falsifier de preuve d'attestation.

## Tests et état de validation

- Les deux nouveaux fichiers ont été compilés localement avec `kotlinc` et des interfaces Android/Kotlin simulées. Ce contrôle vérifie la syntaxe et les signatures locales mais **pas** la compilation Android complète.
- Test JUnit ajouté pour l'ordre et le hash du message signé.
- La compilation CI du `.cs3` et le test réel des API ne sont pas disponibles ici. Aucun statut HTTP de `api.gstrm.mom` n'est garanti.
- Pour diagnostiquer, filtrer `AfterDarkTvGuest`, `AfterDarkNativeHttps` et `AfterDarkResolver` dans Logcat. Aucun jeton ni URL complète signée ne sont journalisés.

## Ce qui n'a pas changé

Accueil et recherche TMDB, lecture/sondes média et sous-titres existants, autres extensions du dépôt, Tor désactivé et absence de navigateur.

## Limite de durée de vie de la clé

AndroidKeyStore conserve normalement la clé sur le terminal jusqu'à suppression ; AfterDark la supprime au prochain chargement de l'extension. La clé n'est donc jamais **réutilisée** d'une session à l'autre, mais peut physiquement exister entre la fin d'une session et le prochain lancement. L'attestation matérielle ne fonctionnerait pas avec une clé ECDSA créée uniquement en mémoire sans chaîne de certificats.

Cette évolution ne confirme toujours pas le fonctionnement de `/play` sans jeton Bearer.
