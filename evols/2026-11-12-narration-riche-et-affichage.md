# 2026-11-12 - Narration d'ouverture riche et affichage de la narration

## Évolution demandée
- S'assurer que les textes narratifs sans spoiler (les lignes `[...]` d'ouverture de scène) sont assez riches
  pour bien amener la scène.
- L'affichage de la narration dans le chat est « un peu moche » : texte petit, gris pâle, en italique.

## Ce qui a été touché
- Skills et documentation d'auteur, mis à jour ensemble : `chat/scenario-builder/ref-writing-tips.md` (section
  « Opening narration »), phase 5 (étape 4 bis), skill `chat-scenario-writing` (règle 3 ter et vérification),
  guide §2.4, `specs/chat.md`. Contenu : lieu et ambiance, PNJ présents et ce qu'ils font, une accroche, deux à
  quatre phrases, test du joueur qui ne lit que ce texte ; jamais de ce qui arrivera ; quatre phrases au plus
  car les PNJ relisent ce texte à chaque tour.
- `chat/src/main/resources/web/chat.html` : `.narrator-note` passe en texte centré, police à empattement
  (Georgia), 1,08 rem, gris foncé, avec un ornement `─── ✦ ───` au-dessus seulement. Choisi sur une maquette
  jetable à trois styles (`chat/target/`, non versionnée).

## Résultat
Aucun prompt modifié. 659 tests du module chat verts. Le bouton de retour en arrière de la narration et le
numéro de tour restent dans le bloc, inchangés.
