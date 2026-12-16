# AfterDark v161 : séparation du parcours TV, de la publicité et de l’attestation

## Constats directement vérifiés dans l’APK GoStrm TV `0.1.2` (versionCode 12)

- L’en-tête `X-App-Build: 12` correspond **bien** à la version de l’APK. `X-App-Platform: android-tv` et l’agent Chrome 147 Mac sont présents dans le client du fichier fourni. Changer arbitrairement la version n’est pas une solution au 426.
- La route TV `/play` prépare un `Authorization: Bearer …` à partir d’une session d’accès. `Ly01.d` obtient d’abord un accès auprès de son service de session. L’absence de formulaire de login visible ne démontre pas qu’un accès invité sans jeton existe pour cette route.
- La méthode native de `/ads/session` obtient elle aussi ce jeton. L’enregistrement d’un appareil avec une clé ECDSA ne remplace pas un jeton de compte.
- Lorsqu’une exception empêche le chargement du service de publicités, le code officiel prévoit d’essayer la lecture malgré tout : message « Pubs : serveur injoignable … la vidéo démarre ». Ceci n’équivaut **pas** à un statut `done=true` ni à une validation fictive de pub.
- Le catalogue `/catalog/titles` ne contient que des métadonnées. Aucune source média n’a été démontrée dans cette réponse.
- L’APK expose ses propres méthodes pour les embeds/lecteurs tiers, mais elles nécessitent un **lien d’intégration de départ**. Elles ne peuvent produire un lien vidéo à partir du seul identifiant TMDB sans point d’entrée serveur exploitable.

## Changements v161

1. La clé privée ECDSA locale (secp256r1) est générée en **mémoire** à chaque `AfterDarkPlugin.load`, avant tout appel réseau, même si le serveur renvoie `upgrade_required`. Sa nouvelle empreinte SHA-256 publique est imprimée en log (`AfterDarkTvGuest`, `clefECDSA=…`). Aucun identifiant persistant et aucun secret copié de l’application officielle.
2. L’ancienne clé matérielle AndroidKeyStore reste supprimée au chargement ; une clé d’**attestation serveur** distincte ne peut être générée qu’après un défi accepté. **La clé éphémère locale n’est pas une attestation acceptée par GoStrm**.
3. La récupération native `/play` est essayée en premier, **sans exigence préalable** d’enregistrement appareil ; les échecs 401 sont mémorisés pour cette session afin d’éviter la répétition de refus identiques. Les 403 spécifiques à un média ne sont pas mémorisés globalement.
4. La recherche d’une source publique dans `/api/watch-title` et `/api/streams` n’a lieu que si la voie TV ne fournit pas de source. Les deux erreurs restent distinguées.
5. Plus de gate artificiel `enrollment → /ads/session → /play` sur le chemin invité. Le code de l’APK prouve que `/ads/session` demande un jeton de session, **pas** simplement une attestation. Les sources réellement publiques peuvent être traitées sans marquer les publicités vues, falsifier un jeton ou simuler une autorisation.
6. Accueil, recherche et fiches TMDB inchangés ; UA Chrome 147, absence de Tor, WebView et login inchangés. Aucun autre fournisseur du dépôt modifié.

## Limite importante

**Ce n’est pas une correction de lecture vérifiée.** D’après les logs fournis, la route TV refuse `/play` en HTTP 401, l’enregistrement répond HTTP 426 (`upgrade_required`) et le site Web renvoie HTTP 403 Cloudflare. Ces codes ne deviennent pas HTTP 200 avec une nouvelle clé ou un nouveau User-Agent. L’accès aux épisodes restera impossible si le serveur ne publie aucune voie anonyme autorisée. Sans capture des échanges d’une lecture réussie dans l’application TV ou API invitée documentée, une reproduction fidèle de cette partie n’est pas confirmable depuis le seul APK.

### Vérification

- Compilation ciblée avec stubs de l’API Android/CloudStream, et vérification de la rotation ECDSA et du filtrage de diagnostics.
- Aucune compilation Gradle Android complète ni lecture vidéo validée dans cet environnement.
