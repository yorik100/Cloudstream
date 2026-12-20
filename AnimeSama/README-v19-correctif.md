# Anime-Sama v19 : conservation des lecteurs de secours

Base : version 18 du module AnimeSama fournie dans `Cloudstream-main(25).zip`.

## Correction
- `loadEpisodeLinks` ne limite plus le résolveur signé à `onePerReader = true`.
- `AnimeSamaSourceSessions` peut conserver plusieurs URL **différentes** pour un même rang de lecteur, tout en dédupliquant globalement les URL identiques (fragments ignorés).
- Les alternatives validées reçoivent des noms distincts (`Lecteur N`, `Lecteur N · Secours 1`, etc.) et sont restituées ensemble au lecteur CloudStream après la collecte.
- Limite de 9 médias distincts par rang, afin d'éviter une explosion de variantes.
- Les tests `AnimeSamaSourceSessionsTest` et `AnimeSamaPlayerTest` comprennent maintenant un cas avec trois adresses valides pour le même rang.

## Portée et limites
- Ce correctif n'ajoute pas d'adresses non publiées par le site.
- Si le serveur ne fournit qu'une adresse ou bloque certains secours, seule la source exploitable sera affichée.
- Tests locaux de la session réussis. Compilation Android complète et comportement de la page Dr. Stone non vérifiés.
- Copiez le dossier `AnimeSama/` dans votre dépôt CloudStream en conservant les autres extensions inchangées.
