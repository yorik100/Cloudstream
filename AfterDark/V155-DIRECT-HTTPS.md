# AfterDark v155 - HTTPS direct

Cette archive est un projet source complet, reconstitué depuis l'archive Cloudstream-main v146 fournie et les différences vérifiées sur la branche main (arbre af5565865eaef8a3afb48a863f1613b93f5e05cb, AfterDark v153). Le patch direct-only v155 déjà fourni est appliqué. Les autres modules, les icônes et les workflows sont inchangés par rapport à cet arbre. Le fichier Gradle racine est celui de main, avec la révision 81b1d424d2.

## Transport
- HttpEngine Android si disponible, HTTPS classique sinon. Le choix du transport est réalisé avant la requête ; un refus HTTP ne déclenche pas de changement de transport.
- Aucun démarrage Tor ou WebView pour la validation du domaine et les appels GoStrm. Les anciennes classes WebView non appelées sont conservées.
- Orchid, son module Kotlin, ses tests et sa documentation spécifique ne sont pas inclus dans cette variante. La branche main d'origine les conserve ; aucun changement n'a été publié sur GitHub.
- Le User-Agent du patch v155 est AfterDark/155 (Android).
- TMDB, les routes API et la découverte du domaine sont conservés. Les améliorations v148 de validation des sous-titres sont réintégrées avec le chemin direct prioritaire ; le choix de route ne dépend plus de Tor.

## Installation
Extraire l'archive dans un nouveau dossier. Si elle est utilisée pour remplacer un dépôt existant, remplacer entièrement le dossier AfterDark, et non le fusionner (notamment supprimer les anciens fichiers AfterDarkEmbeddedTor.kt et AfterDarkEmbeddedTorTest.kt ainsi que leurs dépendances Orchid). Garder build.gradle.kts et settings.gradle.kts à la racine.

## Limites de validation
Le projet Gradle Android complet n'a pas été compilé ici. Les interfaces Android de HttpEngine ont été simulées lors du contrôle Kotlin du patch initial. Aucun test réseau GoStrm réel n'a été réalisé. HTTP/3 dépend du moteur disponible et de la négociation. Cette version ne garantit pas la disparition d'un refus HTTP 403.
