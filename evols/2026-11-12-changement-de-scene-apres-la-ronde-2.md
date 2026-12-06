# 2026-11-12 - Le changement de scène a lieu après la ronde, plus au milieu

## 1. Évolution demandée
Avec deux PNJ actifs, quand le premier écrivait `[NEXT ACT]`, l'acte avançait tout de suite et le second
PNJ de la même ronde parlait dans la scène suivante, sans que le joueur l'ait vue s'installer (et, avec
`{npc-starts}` sur cette scène, l'ouverture voulue par l'auteur était consommée). Décision : le PNJ qui
constate la fin de scène est noté, mais la scène ne change qu'après la ronde.

## 2. Ce qui a été touché
- `ChatServiceImpl.generateRepliesAndFinish` : le déclenchement d'un PNJ principal pose un drapeau
  `nextActTriggered` ; `session.advanceAct()` est appelé une seule fois, après la boucle des locuteurs
  (aussi après un arrêt anticipé par Stop), avant le compactage. Javadoc mise à jour.
- `ChatServiceImplTest` : nouveau test (premier locuteur déclenche, le second répond encore dans l'ancienne
  scène d'après son prompt, la narration de la nouvelle scène clôt la ronde).
- `specs/chat.md` : paragraphe « Fin de ronde » dans « Progression d'actes ».
- Aucun prompt modifié. Pas d'impact sur le guide d'écriture ni sur les skills (comportement transparent
  pour l'auteur).

## 3. Résultat
660 tests verts dans le module chat.
Non traité : une ronde d'ouverture (`/open-scene`) dont le PNJ écrit `[NEXT ACT]` dès sa première réplique
fait toujours avancer l'acte, et peut enchaîner les ouvertures automatiques. Piste proposée, en attente
d'accord : ignorer le `[NEXT ACT]` d'une ronde d'ouverture.
