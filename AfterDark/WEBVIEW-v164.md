# AfterDark v164 pour CloudStream Android

La v164 ouvre GoStrm dans une fenêtre visible de CloudStream. Elle attend que le site affiche son accueil avant de charger le catalogue TMDB. La recherche et les fiches utilisent la même validation. Une page de vérification ou un refus HTTP ne suffit pas pour autoriser le chargement.

## Produire AfterDark.cs3

Avec JDK 17, Android SDK 35, Gradle 8.14.4 et Node 22, exécuter depuis la racine du projet les commandes suivantes.

```sh
node --test scripts/test_afterdark_web.mjs
gradle :AfterDark:testDebugUnitTest :AfterDark:make --stacktrace
```

Le fichier produit est `AfterDark/build/AfterDark.cs3`. L’archive des sources ne s’installe pas dans CloudStream.

Sur GitHub, le workflow manuel **AfterDark - compiler et tester sans publier** exécute les tests et vérifie que le fichier compilé contient les classes du plugin et d’AndroidX WebKit. Télécharger l’artefact **AfterDark-Android** à la fin de l’exécution. Ce workflow n’écrit sur aucune branche. Le workflow de publication du projet reste actif sur les envois vers main ou master.

## Essai sur téléphone ou téléviseur

1. Ouvrir AfterDark au premier plan. Si GoStrm demande une confirmation, la faire dans la fenêtre. La validation réussie reste en mémoire dix minutes. Les appels simultanés de l’accueil et de la recherche partagent la vérification.
2. Choisir le film [L’Homme à la hotte](https://gostrm.mom/watch/movie-1137888) ou [Futurama, saison 3, épisode 2](https://gostrm.mom/watch/tv-615?s=3&e=2). Vérifier que la page correspond à la sélection.
3. Si GoStrm affiche **Pub 1**, **Pub 2**, etc., AfterDark clique automatiquement un bouton visible et dégagé à la fois. La fenêtre secondaire reste visible en mode debug, son coupé, puis se ferme après trois secondes. **Retour** la ferme plus tôt. Si le moteur ne garantit pas la coupure du son, AfterDark bloque la fenêtre secondaire. Le volume de l’appareil reste inchangé.
4. Quand le site active **Lancer la lecture**, AfterDark sollicite une fois ce bouton s’il est visible et dégagé. Si le site attend un geste physique, le sélectionner soi-même. Le site décide si les étapes sont remplies.
5. Le premier flux vérifié ferme les fenêtres d’AfterDark. Essayer aussi le bouton **Fermer** et la mise en arrière-plan pour contrôler que la session s’interrompt.

## Session et diagnostic

La validation, la page de lecture et les fenêtres secondaires ont toutes le même User-Agent, appliqué avant navigation.

```text
Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36
```

[Chrome 159 pour ordinateur](https://chromereleases.googleblog.com/2026/12/stable-channel-update-for-desktop_01009249016.html) utilise le [format réduit de Chromium](https://www.chromium.org/updates/ua-reduction/). La version du moteur reste celle d’Android System WebView.

Les WebViews partagent le profil WebView Android habituel. L’extension observe les réponses de lecture de la page, les médias du lecteur et ses requêtes vidéo. Les réponses d’un autre épisode, les fenêtres externes, les aperçus identifiés et les en-têtes privés du profil sont écartés. Certains flux liés à une session ne seront donc pas utilisables par le lecteur natif. Aucun appel de connexion ou de validation publicitaire de l’APK TV n’est lancé.

Pour diagnostiquer un échec, filtrer les journaux pendant une tentative.

```sh
adb logcat -s AfterDarkWeb AfterDarkProvider AfterDarkMediaProbe
```

- **Accueil GoStrm reconnu** confirme le chargement d’une page de catalogue sur le domaine attendu.
- **Ouverture du lecteur tv-615-s3-e2** permet de vérifier la saison et l’épisode.
- **Sources candidates** indique que le site a exposé des liens. Le contrôle des playlists et des médias vérifie ensuite leur disponibilité.
- **Flux validé** indique le passage au lecteur de CloudStream. Seul un essai sur appareil permet de confirmer la lecture complète.

## Provenance et limites

Base de reconstruction après interruption du poste de travail, [révision 39f5927 de yorik100/Cloudstream](https://github.com/yorik100/Cloudstream/tree/39f5927c7f087981f1b972745e62a3e9bd2711fb). Les 102 fichiers de cette v163 totalisent 887 500 octets, comme l’archive fournie. Leur identité avec le ZIP initial n’a pas pu être comparée octet par octet. Les quatre autres extensions sont reprises sans modification.

Les pages d’accueil, du film et de la série ont été observées dans Chrome jusqu’à l’étape publicitaire. Les tests hors ligne utilisent des pages simulées. La compilation Android, les tests JVM et la lecture réelle après les annonces restent à confirmer. Les documents TV des versions précédentes décrivent l’ancien fonctionnement.
