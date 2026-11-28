FLX4 Pocket 0.8.6

Correctif audio : le Haut-parleur du Pixel 9a reçoit à nouveau le son quand aucun contrôleur ni
enceinte externe n'est branché.

- Le chemin AAudio exclusif (`PROFILE_DIRECT`, `USAGE_GAME`, tampon d'un burst) n'est plus utilisé
  que pour une sortie USB ou Bluetooth explicitement choisie. Sur le Haut-parleur interne du Pixel,
  il pouvait s'ouvrir sans jamais émettre de son.
- "Telephone / sortie par défaut" repasse donc par AudioTrack, le chemin stable des versions 0.7.x.
  Le FLX4 et le Bluetooth gardent AAudio et leur latence réduite.

Rappel 0.8.5 : grille multi-bandes techno/house, calage du kick à ~1 ms, décalage de jog conservé
sous Beat Sync, lancement quantifié dynamique.

Rappel 0.8.4 : native AAudio, Bluetooth et sortie directe à faible latence, jog plus réactif.
