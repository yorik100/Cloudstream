# Anime-Sama v28 — VOE sans domaines codés en dur

Base: v27. Aucun changement dans les parcours des lecteurs 1 (Ansembed) et 3 (Uqload), leur résolution parallèle, la validation des médias ou le filtre audio.

## Correction lecteur VOE

- `loadExtractor()` natif de CloudStream reste la première tentative de TOUS les lecteurs.
- Si aucun lien n'est extrait, un lien HTTPS de forme `/e/<identifiant>` provenant de l'API du lecteur Anime-Sama est un **candidat VOE**, peu importe son nom de domaine ou le nombre de redirections HTTP.
- Pour les autres formes d'URL, on demande la page (avec suivi des redirections HTTP) et on recherche uniquement la signature d'identité VOE dans les métadonnées HTML.
- Dans les deux cas, **seule la classe native `com.lagradost.cloudstream3.extractors.Voe` (sans override de son origine) décode et produit les liens vidéo**. L'essai sur une URL `/e/` n'est pas une attribution certaine : si la classe native ne trouve rien, le lecteur est simplement sans candidat.
- Aucun tableau, nom ou suffixe de domaine VOE n'est conservé. Pas de nouvel extracteur maison.
- Logs: `VOE NATIVE TRY ... evidence=embed-path|page-metadata` et `VOE NATIVE RESULT ... candidates=N`.

L'extracteur natif peut ne rien retourner si VOE change son format de page, son schéma de chiffrement, ou requiert du JavaScript dans un véritable navigateur. La lecture réelle n'est pas vérifiée par ce paquet source.
