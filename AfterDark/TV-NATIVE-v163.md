# AfterDark v163 - tentative de correction du parcours invité

## Modification par rapport à v162

Le dernier APK fourni (`gostrm-tv(1)(2).apk`, versionCode 13) contient un résolveur de liens intégrés qui transforme notamment `/embed/movie-{tmdb}` en `/api/films?id={tmdb}&idType=tmdb`, et `/embed/serie-{tmdb}?sa={season}&epi={episode}` en `/api/series?id={tmdb}&idType=tmdb&sa={season}&epi={episode}`. Ces routes **ne sont pas les mêmes** que l'API OAuth `/play` et ses réponses HTTP 401. Elles sont maintenant essayées en priorité : d'abord sur l'hôte TV `api.gstrm.mom`, puis sur le domaine GoStrm. Il s'agit d'une tentative de compatibilité : l'APK effectue la transformation relativement à l'hôte du lecteur intégré, et l'accessibilité de ces routes sur les deux origines testées n'est pas encore confirmée.

Les liens éventuellement reçus, et non le catalogue TMDB, sont analysés comme sources vidéo, y compris les groupes VF, VO, VOSTFR et URLs HTTPS protocol-relative. Le contexte Referer correspond à la page d'embed attendue par le résolveur, sauf en présence d'un Referer explicite du serveur. L'en-tête `X-Play-Grant`, lorsque le **serveur le fournit**, n'est conservé que sur les URL de même domaine. Il n'est jamais inventé ni envoyé vers un autre domaine dans le contrôle des segments HLS.

`/play` reste une voie de secours facultative : elle est interrogée **seulement si aucune source intégrée n'a été trouvée**. Si elle renvoie 401, l'extension l'affiche sans simuler l'authentification. Aucun contournement de publicité n'est introduit.

## Comportements préservés

- Accueil, recherche et fiches TMDB.
- Build TV = 13, User-Agent Chrome 147 macOS.
- Nouvelle clé ECDSA locale à chaque chargement de l'extension ; aucune réutilisation de la précédente.
- Aucun login, navigateur, WebView ou Tor.
- Validation réelle des manifests/segments vidéo par les extracteurs existants.

## Validation / limites

La compilation Kotlin ciblée avec stubs, les tests de correspondance des routes et les contrôles du ZIP sont exécutés localement. Le build Android complet et la lecture d'un épisode ne peuvent pas être vérifiés ici. La réception des API `/api/films` et `/api/series` peut rester refusée par le serveur ou Cloudflare, et le cas échéant la lecture n'est pas rétablie. Le mécanisme officiel de publicités requiert parfois une autorisation de session qui n'a pas été établie sans login.

Pour le prochain essai, rechercher `AfterDarkTvGuest: TV embed catalogue`, `AfterDarkTvEmbeds:` puis le statut de `/play` dans Logcat. Ne pas interpréter la seule présence d'une clé ECDSA comme un enregistrement accepté.
