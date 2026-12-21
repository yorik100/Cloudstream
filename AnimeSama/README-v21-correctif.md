# Anime-Sama v21 : lecteurs distincts et sélection audio

- Maximum une source publiée par rang de lecteur (`Lecteur 1`, `Lecteur 2`, `Lecteur 3`).
- Correction du dédoublonnage : deux lecteurs différents ne sont plus supprimés s’ils aboutissent à la même URL média.
- Une recherche dont certains lecteurs ont échoué n’est pas mise en cache comme une recherche complète.
- Inspection audio native MP4 / HLS / DASH / MPEG-TS réutilisée depuis Frembed v76. Une variante confirmée silencieuse est exclue ; les métadonnées inconnues ne sont pas déclarées silencieuses.
- HLS préféré au MP4 à preuve audio comparable, sans filtrer sur un hébergeur, une résolution ou « 720p ».
- Uniquement des sources réellement obtenues et validées ; les lecteurs non résolus ne sont jamais inventés.

Contrôle Kotlin ciblé et simulations hors ligne possibles ; aucun test Android réel ni garantie de trois lecteurs pour Dr. Stone.
