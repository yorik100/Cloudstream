# AfterDark v173 – Offline

Seuls AfterDarkPlugin et AfterDarkProvider sont actifs. Aucun client HTTP, navigateur, résolveur, probe ou catalogue n’est instancié. Toutes les entrées du provider renvoient immédiatement une erreur locale. Le lien officiel est du texte, sans ouverture automatique ; sa cliquabilité dépend de CloudStream.

Les anciennes sources sont conservées dans offline-backup, hors du source set Gradle. Le résolveur TopSiteStreaming et KeepLink y est intact. Le workflow KeepLink ignore AfterDark uniquement ; les autres extensions restent inchangées. KeepLinkAfterDark.txt reste inchangé. Les tests AfterDark et leur workflow dédié ont été supprimés. Pour réactiver, réintégrer les sources et dépendances appropriées et retirer la condition de suspension du workflow. Le backup historique n’est pas une version compilable autonome (probe retiré).

Aucune compilation ni test exécuté pour cette livraison.
