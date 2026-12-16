# AfterDark v162 : alignement avec APK GoStrm TV versionCode 13

## Preuves tirées des APK fournis

- APK précédent `gostrm-tv(2).apk` : manifeste `versionCode=12`, `versionName=0.1.2`, code des requêtes `X-App-Build: 12`.
- Dernier APK `gostrm-tv(1)(2).apk` : manifeste `versionCode=13`, `versionName=0.1.2`, code des requêtes `X-App-Build: 13`.
- `X-App-Platform: android-tv` est conservé dans les deux APK.
- User-Agent de streaming Chrome 147 macOS toujours présent.
- Les routes `/library/devices/challenge`, `/library/devices`, `/ads/session`, `/play` et les routes `/catalog/*` restent présentes.

## Correction précise

La v161 transmet toujours `X-App-Build: 12` et GoStrm a répondu HTTP 426 `upgrade_required`. La v162 transmet maintenant **13** sur **tous les appels à l'API TV**, comme le nouvel APK. Le chargement indique `v162 TV-build=13` dans Logcat afin d'éviter les confusions de version.

Tous les autres mécanismes sont inchangés : nouvelle paire ECDSA locale à chaque chargement, enregistrement par attestation uniquement après défi valide, aucune conservation de l'identité d'appareil entre chargements, accueil/recherche TMDB, aucune connexion, aucun Tor ou WebView.

## Important : limitations

- Le HTTP 426 peut disparaître avec la nouvelle version du client, mais **ce n'est pas vérifié** ; d'autres exigences serveur sont possibles.
- La clé ECDSA générée dès le chargement est **locale**, non enregistrée. Elle ne constitue pas un jeton Bearer ni une attestation acceptée.
- L'APK utilise une session d'accès pour `/play` et `/ads/session` dans le code inspecté. L'accès invité ne devient pas automatiquement autorisé par le seul `X-App-Build`.
- Aucune validation de publicité n'est inventée, aucune identité privée de l'APK n'est copiée.
- Ni compilation Gradle Android complète ni lecture d'épisode réelle ne sont validées dans cet environnement.

## Vérification attendue sur appareil

Voir `AfterDarkTvGuest: v162 TV-build=13` puis le code HTTP du challenge et de `/play`. Seul un HTTP 200 permettant de récupérer une vraie source et un test de lecture confirmeraient le fonctionnement.
