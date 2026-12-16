# AfterDark v160 : correctifs réseau et diagnostic des refus TV

## Analyse des APK fournis

Cette version est fondée sur l’APK `gostrm-tv(2).apk` et les sources de v159 fournies par l’utilisateur.

- La méthode de l’APK qui réalise `POST /ads/session` récupère d’abord un jeton d’accès et ajoute `Authorization: Bearer ...`; elle échoue avec « Pas connecté » si ce jeton manque. L'appel sans autorisation effectué par v159 n'était pas fidèle à cette méthode.
- `GET /play` utilise également un jeton Bearer dans l’APK. Le fait que l’application ne montre pas un formulaire de login ne suffit pas à démontrer que l’API accepte une requête véritablement non authentifiée.
- Le modèle JSON `/catalog/titles/{id}` décrit **des métadonnées** de titre et de saisons, **pas** des embeds. La v159 recherchait des lecteurs là où aucun ne pouvait être présent.
- `POST /library/devices/challenge` renvoie actuellement HTTP 426 sur l'installation utilisateur ; en l'absence de défi, il n'y a pas de nouvelle clé d'attestation enregistrée. Ce n'est pas résolu par un User-Agent différent.
- Le site `gostrm.mom/api/watch-title` renvoie toujours HTTP 403 (Cloudflare) d'après les logs fournis.

## Correctifs apportés

- L’accueil, la recherche et les fiches continuent d’utiliser TMDB. Aucun test de domaine GoStrm requis pour les afficher.
- Les requêtes directes GoStrm `/api/watch-title` et `/api/streams` sont conservées si elles sont autorisées.
- Suppression du faux parcours de sources via `/catalog/search` et `/catalog/titles`, ainsi que des requêtes réseau répétées correspondantes.
- Les sessions publicitaires sont demandées uniquement lorsqu'un appareil a été réellement enregistré ou lorsqu'il existe déjà une source publiquement accessible. Une réponse de serveur 401 n'est jamais présentée comme une publicité validée.
- Les requêtes POST ne portent un corps JSON que lorsqu'un corps est spécifié ; l'API TV officielle envoie `/ads/session` sans contenu JSON.
- Les refus HTTP 426, 401 et 403 sont distingués ; seuls les codes d’erreur techniques de la réponse sont affichés, jamais des jetons ou corps secrets.
- À chaque chargement de l'extension, le dernier identifiant et la clé AndroidKeyStore sont supprimés et l’identifiant local de session est renouvelé. La nouvelle clé attestée ne peut être générée qu'après la réception d’un défi valide. **Aucune fausse attestation n’est envoyée.**
- L’User-Agent Chrome 147 macOS observé dans l’APK est conservé sur les transports GoStrm. Aucun navigateur, Tor ou système de login n'est ajouté.
- Aucun événement de visionnage, aucune complétion de publicité et aucune permission serveur ne sont simulés.

## Limite réelle, à ne pas masquer

Cette version **ne restaure pas encore la lecture d'épisodes** sur le réseau constaté : le fournisseur rejette le défi appareil (426), l’accès Web (403) et les routes de lecture/publicité exigent une autorisation (401). L’extension ne peut déduire un jeton Bearer ni générer une attestation acceptée depuis une réponse 426.

Un correctif pleinement fonctionnel sans login exige une interface invité officiellement utilisable par un client externe, ou une source vidéo réellement publiée par le service. Aucun mécanisme compatible n'a été démontré dans les deux APK inspectés.

## Vérification

Compilations ciblées Kotlin avec stubs, tests de sûreté du diagnostic et vérification du ZIP. Compilation Gradle CloudStream complète et tests réseau Android non disponibles dans l'environnement de travail. Ne pas considérer le succès de compilation ciblée comme preuve de fonctionnement de la lecture.
