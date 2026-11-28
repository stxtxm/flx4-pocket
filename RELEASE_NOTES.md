FLX4 Pocket 0.8.1

SYNC : les trois cas que tu as décrits sont traités :

- **Master à l'arrêt ou au cue** : le deck synchronisé s'aligne une fois sur la phase où le master
  est garé, puis suit seulement son tempo. Avant, sans master en lecture, la phase n'était jamais
  alignée du tout.
- **Saut au moment du pressing** : l'alignement utilise maintenant une fondue de ~12 ms au lieu de
  3 ms (les cues et les boucles gardent leur fondue courte).
- **Décalage d'un demi-temps avec une loop** : corriger la grille déplace aussi les points IN/OUT
  qui en sont issus ; sinon la boucle retombait hors phase à chaque tour et défaisait le SYNC.

Rappel de 0.8.0 : verrouillage de phase sur l'attaque des graves des deux waveforms (correction de
quelques ms, plafonnée à un quart de beat), grilles posées sur un charleston décalées d'un demi-beat,
loop quantifiée avec Q.

Rappel de 0.7.9 : blocs de 64 frames, récupération du tampon après un underrun, chemin fast tenté
en 16 bits.
