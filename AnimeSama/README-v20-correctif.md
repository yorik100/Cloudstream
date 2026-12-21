# Anime-Sama v20 · un lecteur = une source

- Une source maximum pour chaque lecteur **numéroté**. Trois lecteurs valides produisent au plus trois sources.
- Les lecteurs 2 et 3 sont résolus indépendamment du lecteur 1.
- Le chargement de la saison examine les scripts JavaScript HTTPS de la même origine, y compris les noms de fichier non descriptifs : ils peuvent contenir `eps2` et `eps3`.
- Les déclarations `epsN` répétées et partielles sont fusionnées sans décaler les épisodes.
- Une erreur isolée pendant le chargement du lecteur 1 n'annule plus les autres lecteurs déjà signés.
- Les sources d'un épisode sont publiées en lot afin d'éviter l'autoplay avant le lecteur 3.
- Pas de WebView ajoutée. Aucune modification des autres extensions.

Vérifications : tests statiques et unitaires ciblés. La lecture sur le site en direct et la compilation Android complète ne sont pas vérifiées.
