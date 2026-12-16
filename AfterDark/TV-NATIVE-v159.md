# AfterDark v159 : parcours publicitaire TV invité (expérimental)

## Éléments identifiés dans l'APK fourni

L'APK `gostrm-tv(2).apk` est identique (SHA-256) à la version précédente. Son code compilé contient :
- `POST /ads/session` : demande une session avec `id`, `ads` et `expiresIn`.
- `GET /ads/session/{id}` : renvoie l'état `ads` et `done`.
- Chaque entrée d'annonce contient `id`, `scanUrl` et `scanned`.
- Texte d'interface : « Scanne chaque code avec ton téléphone : la pub s'ouvre dessus. La vidéo démarre dès qu'elles sont toutes vues. »

Il ne faut pas confondre ce parcours avec `/play` (où le client officiel envoie aussi un Bearer). L'APK ne permet pas de déduire qu'une simple publicité crée un jeton de compte.

## Changements v159

- La lecture déclenche une seule session publicitaire TV invité par titre/épisode, en mémoire, avec TTL fourni par le serveur.
- Les liens `scanUrl` non validés sont affichés dans le message d'erreur CloudStream. L'utilisateur doit les ouvrir sur son téléphone et réellement consulter les publicités. L'extension ne les ouvre pas et n'envoie aucune fausse confirmation.
- Au prochain appui sur **Réessayer**, `GET /ads/session/{id}` vérifie l'état. Aucune boucle de polling automatique ni rafale de requêtes.
- La lecture ne progresse vers l'API TV que lorsque `done=true` a été réellement renvoyé par le serveur, ou lorsque le serveur a explicitement créé une session avec **zéro publicité**, comme le fait l'APK. Elle essaie `/play` sans compte et garde le fallback natif des embeds existant en v158. Un HTTP 401/403 est signalé, pas contourné.
- Les états et URL publicitaires sont seulement conservés en mémoire pour la durée de la session/du plugin. Ils ne sont jamais journalisés dans les logs.
- Accueil, recherche et métadonnées TMDB inchangés. Tor et WebView inchangés, toujours désactivés ; User-Agent Chrome 147 macOS conservé.

## Limitation majeure

CloudStream `loadLinks` n'offre pas d'interface standard pour afficher plusieurs QR codes et gérer une navigation mobile. La v159 affiche les **adresses à ouvrir** dans l'erreur plutôt qu'un QR visuel. Sur Android TV, ce n'est pas aussi ergonomique que l'application officielle. L'accès aux sources vidéo **n'est pas garanti** après l'annonce : `/play` peut toujours exiger un jeton Bearer, et l'API publique peut ne retourner aucune URL intégrée.

Ne pas présenter cette version comme une restauration confirmée de lecture. La prise en charge complète des QR codes et la liaison fiable avec le lecteur nécessiteraient une intégration UI côté application CloudStream ou une API publique explicitement documentée.

## Vérification

Le module `AfterDarkTvAdGate.kt` compile localement avec Kotlin et les interfaces JSON/Android simulées. Des tests unitaires sont fournis, mais la compilation Gradle Android et le fonctionnement réseau réel ne sont pas vérifiés ici.
