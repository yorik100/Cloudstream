# Flemmix v73 : VOE sans domaine fixe

Base : Flemmix v72 (conserve le clic initial confirmé et les correctifs CS3D).

## Cause

Le navigateur de fiche rejetait les iframe VOE nouvellement hébergées,
avant même de lancer l’extraction native, car `isKnownHost()` dépendait
d’une liste de domaines fixes. Le même blocage existait dans `queueNative`.

## Correctif

- Plus aucun alias de domaine VOE tournant en dur (suppression de l’ancien
  domaine `allisonargueworker.com`).
- Une iframe HTTPS `/e/<identifiant>` est une candidate VOE (longueur 6 à 128,
  caractères alphanumériques, `_`, `-`; aucun identifiant de connexion, port
  non standard ou protocole non HTTPS).
- Elle est acceptée à la découverte **et** lors de la mise en file native.
- Pour une URL candidate, `loadExtractor()` natif de CloudStream est appelé **avant**
  toute tentative VOE forcée. Si (et seulement si) aucun média n’est émis,
  `Voe.getUrl()` natif est essayé avec l’origine du domaine tournant. Un booléen
  `routed=true` sans lien vidéo ne suffit pas. En dernier recours, le secours
  HTTP/HTML existant reste disponible.
- L’identification de famille choisit VOE seulement après les alias de
  domaines déjà connus et les noms explicitement reconnus pour les autres
  lecteurs. Un `/e/` arbitraire ne suffit jamais à produire un lien vidéo :
  le flux doit venir de `Voe` natif, ou du secours HTTP existant.
- Nom générique « Lecteur » requalifié « Voe » dès qu’une URL candidate
  a été obtenue.
- Logs sans URL : `VOE · natif normal : ...`, puis seulement si nécessaire
  `Voe · natif VOE forcé · ...`.

## Non modifié

Le clic initial, la WebView, les règles de sélection d’épisode et de langue,
la résolution parallèle, l’extracteur natif, la sélection audio, la protection
contre les doublons, les autres familles et l’interface des options.

## Tests

`kotlinc ...` sur les classes pures et scénarios positifs/négatifs du sélecteur.
`node --test Flemmix/tests/fiche.test.cjs` pour le lecteur en WebView simulée.
Le site en direct, CS3D et une compilation Gradle Android complète ne sont
pas vérifiés par ces tests locaux.

Tests additionnels : `python Flemmix/tests/test_voe_native_first.py`,
`Flemmix/tests/VoeRotatingHostTest.kt` (avec les classes pures FlemmixModels,
FlemmixHostFamilies et FlemmixSourceNaming).
