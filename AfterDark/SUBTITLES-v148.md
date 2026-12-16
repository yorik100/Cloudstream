# AfterDark v148 — sous-titres

Base : archive `Cloudstream-main-AfterDark147-CI-gradle-fix.zip`.

## Anomalies constatées

- GoStrm publie des références signées `/api/subtitle?u=...&s=...`. La présence d'une piste dans la liste ne garantit pas que son fichier soit accessible au lecteur. Le navigateur a reçu 200, mais le curl direct du site a reçu 403. Le statut HTTP exact du lecteur CS3D n'a pas été enregistré.
- Les 14 réponses capturées pour Dr. STONE S01E02 sont du WebVTT UTF-8. Les URL signées n'ont pas d'extension; CloudStream Android choisit le MIME depuis la fin de l'URL et utilise SubRip par défaut.
- La piste française capturée contient 272 séquences d'encodage corrompu et 287 repères. Les 13 autres pistes ne présentent pas ces séquences. L'origine exacte de la corruption n'a pas été prouvée.
- CS3D refuse explicitement les URL non-HTTP provenant des extensions (`SubtitleOrigin.URL`). `SubtitleFile` ne propose que langue, URL et en-têtes; un `file://` produit par le plugin n'est donc pas une solution pour les deux clients existants.

## Modifications

- Vérification directe des fichiers annoncés par `/api/subtitle` avec `app.get`, limitée à 512 Kio et 6 secondes par essai. Les autres pistes externes restent inchangées.
- Repli sur l'adresse Stremio explicitement fournie dans la réponse GoStrm, uniquement pour les hôtes et chemins de sous-titres autorisés; aucune transmission des en-têtes de GoStrm au fournisseur. Priorité au chemin direct existant si le site ne nécessite pas Tor.
- Si besoin, essai de la représentation du même fichier Stremio sans la conversion d'encodage côté fournisseur. Chaque représentation doit renvoyer HTTP 200, un texte UTF-8 valide, un format pris en charge et au moins un repère. Une variante d'un fichier précédemment reconnu est ignorée si le nombre de repères diffère. Le choix privilégie les réponses sans marqueurs de corruption.
- Fragment `#subtitle.vtt`, `#subtitle.srt` ou `#subtitle.ttml` ajouté selon le contenu. Ce fragment n'est pas envoyé au serveur; la signature et la requête HTTP restent intactes. Aucune invention d'une extension côté serveur.
- Les pistes dont aucun chemin direct n'est utilisable ne sont pas publiées, avec diagnostic dans Logcat. Un texte encore corrompu peut être publié si c'est la seule variante utilisable, mais l'anomalie est journalisée.
- Recherche de sous-titres concurrente des vérifications vidéo; quatre vérifications simultanées et budget de 30 secondes. Aucun changement de route pour la vidéo, de validation obligatoire de GoStrm, de TMDB ou de logique de démarrage Tor.

## Tests et limites

- Politique Kotlin compilée/exécutée avec kotlinc 1.9.0. Les 14 fichiers réels fournis par l'utilisateur ont été analysés : format et nombres de repères corrects (287, 309, 343, 396, 278, 255, 282, 334, 260, 275, 342, 536, 343, 317); corruption détectée uniquement sur la piste française.
- Tests locaux sur URL, HTML, fichier vide, SRT, WebVTT, et intégration HTTP simulée : succès, choix de variante saine, échec des trois routes, conservation du chemin direct existant et non-transmission des en-têtes au fournisseur.
- Quatre tests JUnit ajoutés au dépôt. Le projet Gradle Android complet n'a pas été compilé ici (Gradle et SDK Android non disponibles); les tests JUnit n'ont pas été lancés par Gradle. Les tests de politique et intégration ci-dessus ont été exécutés séparément.
- Aucun accès HTTP direct au fournisseur Stremio n'a pu être confirmé depuis cet environnement. Le correctif ne peut donc pas promettre que les pistes seront disponibles chez chaque utilisateur. Le lecteur téléchargera toujours l'URL validée lui-même et peut rencontrer une différence réseau/expiration ultérieure. La variante sans conversion est elle aussi vérifiée à l'exécution, pas considérée d'avance comme utilisable.
- Une réparation locale du texte et sa remise au lecteur, lorsque toutes les URL distantes sont inaccessibles, exigent une API de transfert de contenu prise en charge par le client hôte. Ne pas supprimer la protection CS3D contre les fichiers locaux d'extensions. Le patch ne prétend pas ajouter ce mécanisme aux clients non modifiés.

## Validation sur les appareils

Après compilation/publication de la version 148, ouvrir Dr. STONE S01E02 puis sélectionner une piste française et anglaise. Sur Android/MuMu, filtrer `AfterDarkSubtitles` dans logcat. Les lignes indiquent HTTP, hôte, format, nombre de repères et anomalies; elles n'incluent pas les URL signées. Sur CS3D, relever aussi le message du lecteur si une piste validée échoue. Cette validation sur appareils n'a pas été effectuée dans cet environnement.
