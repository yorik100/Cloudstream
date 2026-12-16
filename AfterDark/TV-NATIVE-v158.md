# AfterDark v158 · Résolution native des sources intégrées (expérimentale)

## Objectif

Maintenir le catalogue, les fiches et la recherche TMDB, sans compte utilisateur, Tor, serveur privé ou navigateur. La v157 appelait `GET /play` sur l'API TV, qui exige un Bearer et retournait 401 : ce parcours n'est plus invoqué dans le chargement des liens.

## Fonctionnement actuel

1. `AfterDarkTvEmbeddedSources.discover` essaie directement les API Web `/api/watch-title` puis `/api/streams` sans exiger d'abord un HTTP 200 sur `/`. Un HTTP 403 n'est ni réessayé via Tor ni converti en faux résultat vide.
2. Si aucune source n'est fournie, l'extension essaie les endpoints de catalogue TV `GET /catalog/search?query=...&page=1` et `GET /catalog/titles/{type}-{tmdb}` sur `https://api.gstrm.mom`. Seules des URLs de lecture **effectivement publiées** dans les réponses JSON sont utilisées. Les métadonnées TMDB seules ne deviennent jamais un lien vidéo.
3. Les sources directes continuent de passer par `AfterDarkMediaProbe.validate` avant publication. Les pages intégrées passent **d'abord** par `AfterDarkNativeEmbedApi`, puis par `AfterDarkNativeEmbedResolver` et, si nécessaire, les extracteurs CloudStream déjà présents.
4. Selon le type d'embed, un résolveur indépendant dérive la route de la **même origine** `/api/films?id=...&idType=tmdb` ou `/api/series?id=...&idType=tmdb&sa=...&epi=...` (formats vus dans l'APK), fait un POST `/api/stream` avec `filecode` et `device=web`, ou lit le paramètre publié `window.P2.t` et fait un POST `/api/v2/stream` avec `t`. Les URLs retournées sont validées comme médias avant d'être proposées.
5. User-Agent Chrome 147 macOS relevé dans l'APK sur ces requêtes ; aucun jeton OAuth, login, clef privée de l'APK ou contournement de refus serveur. Les seuls domaines ciblés pour les API d'embed sont ceux présents dans les URLs intégrées, pas des domaines de streaming supposés.

## Limites importantes

- **Le 401 de `/play` disparaît parce que la route `/play` n'est plus appelée. Cela ne garantit pas de récupérer un épisode.** Le catalogue TV peut contenir uniquement des métadonnées sans lien de lecture, tandis que le site public peut rester bloqué par Cloudflare (403). Dans ce cas, le diagnostic explique explicitement qu'aucune source intégrée publique n'a été fournie.
- `/api/stream`, `/api/v2/stream`, `/api/films` et `/api/series` sont des API des **hébergeurs intégrés** découvertes dans l'APK, pas des endpoints universels de `api.gstrm.mom`. Elles ne sont sollicitées que sur le domaine d'un lecteur effectivement fourni.
- Le parsing et la résolution sont volontairement bornés en taille, profondeur, nombre de candidats et durée. Aucune URL privée, HTTP non chiffrée, ou IP locale n'est acceptée depuis les JSON du catalogue.
- L'enregistrement de la version précédente reste disponible dans le code, avec effacement de la clef précédente à chaque chargement de l'extension, mais **le nouveau parcours de lecture n'y a pas recours**, car les API sélectionnées sont anonymes. Aucune identité persistante n'est nécessaire pour cette fonctionnalité.
- La compilation Android complète et la lecture réelle ne peuvent pas être vérifiées dans cet environnement. Les trois nouveaux modules ont été compilés avec Kotlin en utilisant des stubs des API Android/CloudStream, et leur syntaxe est valide, mais cela ne valide pas les requêtes réelles ni les contrats de l'APK à l'exécution.

## Diagnostic

Filtrer `AfterDarkTvEmbeds`, `AfterDarkNativeEmbedApi`, `AfterDarkNativeHttps` et `AfterDarkProvider`. Les lignes de recherche et de lecture donnent les codes HTTP par étape, sans enregistrer de jetons, de codes d'appareil ni les URLs signées des médias.
