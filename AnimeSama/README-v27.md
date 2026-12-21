# Anime-Sama v27 - VOE / extracteurs natifs CloudStream

- Les trois URLs de lecteurs sont envoyées d'abord à `loadExtractor()` (natif CloudStream).
- Le domaine tournant `teresapoliticallearn.com` n'est pas répertorié dans le registre CloudStream. Lorsqu'aucun résultat n'a été émis par `loadExtractor`, une instance de la classe **native** `com.lagradost.cloudstream3.extractors.Voe` est appelée avec ce domaine comme `mainUrl`. Les nouveaux domaines VOE peuvent être reconnus par des métadonnées VOE de la page après une requête bornée.
- Aucun décodeur VOE indépendant, aucun réécriture de lien ou vidéo fictive.
- Le lecteur Uqload continue à passer par le `loadExtractor()` de CloudStream.
- Le lecteur Ansembed passe également par `loadExtractor()` en premier; en l'absence d'extracteur Ansembed dans le registre natif officiel, le secours HLS existant reste actif pour ne pas casser le lecteur 1.
- Journaux supplémentaires `NATIVE`, `VOE IDENTIFY`, `VOE NATIVE ALIAS` sans URL vidéo ni jeton.
- Les vérifications audio, HLS, l'ordre de lecteurs et la publication en lot v26 sont conservés.

Vérifier sur CloudStream/CS3D et collecter les logs ASDEBUG si `VOE NATIVE ALIAS candidates=0` persiste. Ce ZIP est du code source, pas un APK compilé.
