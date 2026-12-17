# CloudStream — AfterDark + Anime-Sama + Frembed + Flemmix/Wiflix + Purstream

Ce dépôt contient plusieurs extensions pour [CloudStream](https://github.com/recloudstream/cloudstream).

> [!IMPORTANT]\
> Pour télécharger CloudStream, consulter sa documentation ou obtenir des informations fiables sur le projet, utilisez les ressources officielles :
>
> - **CloudStream officiel :** [https://github.com/recloudstream/cloudstream](https://github.com/recloudstream/cloudstream)
> - **CloudStream Wiki :** [https://cloudstream.miraheze.org/wiki/Main_Page](https://cloudstream.miraheze.org/wiki/Main_Page)
>
> Évitez les sites non officiels se faisant passer pour CloudStream.

## Extensions

### AfterDark v173 – Offline

- Extension temporairement indisponible, sans requêtes réseau ni WebView.
- Android TV : [application officielle](https://gostrm.mom/application).
- Résolution TopSiteStreaming / KeepLink conservée hors des sources compilées.
- Mise à jour automatique de KeepLinkAfterDark suspendue.

### Frembed

- Support natif des films et séries.
- Indicateur du temps restant lorsqu'un épisode de série n'est pas encore sorti.
- Affichage du nom et de la description des épisodes.
- Résolution automatique du domaine actif.

### Flemmix / Wiflix

- Support natif des films et séries.
- Indicateur du temps restant lorsqu'un épisode de série n'est pas encore sorti.
- Affichage du nom et de la description des épisodes.
- Résolution automatique du domaine actif.

### Purstream v33

- Catalogue paginé de films et de séries, avec recherche et recherche rapide dans Purstream.
- Fiches et épisodes issus du catalogue Purstream. Les liens de lecture sont demandés au moment de lancer la vidéo.
- Le bouton de [purstream.wiki](https://purstream.wiki/) indique le domaine actif. Si le wiki est indisponible, l’extension lit `KeepLinkPurstream.txt`.
- Le workflow KeepLink actualise le lien et l’icône `icons/KeepLinkPurstream.png`. Une panne du wiki conserve les dernières valeurs valides.

### Anime-sama

- Catalogue natif.
- Recherche native.
- Lecture native.
- Résolution automatique du domaine actif.

## Installation

Ajoutez l'URL suivante comme dépôt dans CloudStream :

```text
https://raw.githubusercontent.com/yorik100/Cloudstream/builds/repo.json
```

## Publication

Le workflow `.github/workflows/build.yml` compile les cinq modules puis publie les fichiers suivants dans la branche `builds` :

```text
AfterDark.cs3
AnimeSama.cs3
Frembed.cs3
Flemmix.cs3
Purstream.cs3
plugins.json
repo.json
```

## Liens CloudStream

- [Dépôt GitHub officiel de CloudStream](https://github.com/recloudstream/cloudstream)
- [Wiki officiel de CloudStream](https://cloudstream.miraheze.org/wiki/Main_Page)
- [Liste des dépôts CloudStream](https://github.com/recloudstream/cs-repos)

## Avertissement

CloudStream est un lecteur multimédia basé sur un système d'extensions. CloudStream ne fournit pas de sources vidéo par défaut. Les extensions tierces ne sont pas nécessairement développées, maintenues ou approuvées par l'équipe CloudStream.

Pour toute information concernant l'application elle-même, consultez le [dépôt officiel CloudStream](https://github.com/recloudstream/cloudstream) ou le [CloudStream Wiki](https://cloudstream.miraheze.org/wiki/Main_Page).
