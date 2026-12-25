# Flemmix v71

Cette version repart de la v68 « Noms des lecteurs ». Le numéro 71 permet de la distinguer des versions 69 et 70.

## Démarrage de la recherche

La v68 installait un gestionnaire de survol avec `setOnHoverListener` dans les deux modes d’affichage. La couche Android du code CS3D fourni ne définit ni cette méthode ni son interface. Une erreur de liaison pouvait donc interrompre la préparation de la vue avant le chargement de la fiche. La vue filtre désormais les entrées directement et garde une opacité de 0,00 en mode masqué.

Après validation de l’adresse et chargement de la fiche, l’extension attend un document prêt et une zone neutre stable. Elle envoie un seul appui natif suivi du relâchement. Elle vérifie que le même document a reçu l’appui et le clic. Sans confirmation, elle arrête la tentative et indique l’étape atteinte. Elle ne renvoie aucun clic initial.

Le dézoom, l’analyse des lecteurs et la file d’extraction commencent après confirmation. Les boutons de l’épisode demandé sont accessibles même si la page crée son iframe plus tard. Si la sélection d’un épisode active déjà son premier lecteur, l’extension attend son résultat. La WebView reste sur la fiche. Les extracteurs natifs reçoivent chaque adresse au fil de sa découverte.

## Diagnostic

Dans les options de Flemmix, **Copier le diagnostic** relit le dernier état disponible. Il indique la réception du clic initial, les boutons traités, les iframes acceptées, les hôtes non reconnus et les résultats des extracteurs. Le dernier état est conservé dans le dossier privé de l’application pour les hôtes qui ouvrent les options dans une autre instance. Il ne contient ni cookie, ni jeton de lecture, ni URL complète.

## Vérification

Depuis la racine du projet, `node --test Flemmix/tests/fiche.test.cjs` exécute les tests hors ligne avec Node.js 20 ou plus récent. Les tests chargent les scripts directement depuis les sources Kotlin et simulent les événements du document. Ils couvrent notamment l’absence de clic, les changements de fiche, une iframe tardive et deux groupes de trois lecteurs. Ils ne testent pas la couche native du navigateur.

La tâche de compilation du projet est `gradle :Flemmix:make` avec la configuration du workflow de compilation du dépôt.
