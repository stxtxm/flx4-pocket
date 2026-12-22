FLX4 Pocket 0.9.0

Correctif audio, latence Bluetooth et calage des waveforms.

- **Beat sync : toucher un deck n'entraîne plus l'autre.** Quand SYNC est actif, toucher le deck
  maître (lecture/pause, CUE, recherche, hot cue, beat jump, memory cue, jog, scratch, nudge)
  transmet le rôle de référence au deck qui continue de jouer, comme sur du matériel Pioneer :
  ce deck garde sa vitesse et sa position, sans bouger, et le deck touché s'aligne sur lui en
  gardant le décalage manuel voulu. Avant, le deck synchronisé poursuivait la main du maître et
  sautait ou dérivait hors du beat. Même correction dans l'autre sens.
- **Réglage de décalage Bluetooth (menu AUDIO) :** un curseur de 0 à 600 ms avance les
  waveforms et TAP du délai de l'enceinte, pour que le beat affiché corresponde au son entendu.
  Il ne s'applique que sur une sortie Bluetooth et reste enregistré. Commence vers 200 ms,
  puis ajuste à l'oreille jusqu'à ce que le kick à l'écran tombe avec celui de l'enceinte.
- **Sens du fader de tempo corrigé :** monter le fader FLX4 accélère le morceau, le baisser le
  ralentit. Même correction pour le fader à l'écran et la flèche de reprise.
- **Latence Bluetooth réduite (Pixel 9a + enceinte Sony) :** le flux AAudio Bluetooth prend le
  taux de l'enceinte sans rééchantillonnage, avec un seul flux ouvert sur la liaison et le mode
  faible latence `USAGE_GAME` demandé en premier. Le tampon démarre à un burst et reste au plus
  petit que le HAL Bluetooth accepte ; il ne redescend plus sous une taille qui a déjà provoqué
  un trou, donc plus de clic suivi d'une remontée toutes les 30 secondes. Le codec (SBC, AAC,
  LDAC) et l'enceinte gardent leur propre délai, qu'aucune application ne peut retirer.
- **Haut-parleur du Pixel 9a :** il reçoit à nouveau le son quand aucun contrôleur ni enceinte
  externe n'est branché. Le chemin AAudio exclusif n'est plus utilisé que pour une sortie USB ou
  Bluetooth explicitement choisie ; "Téléphone / sortie par défaut" repasse par AudioTrack, le
  chemin stable des versions 0.7.x.

Rappel 0.8.5 : grille multi-bandes techno/house, calage du kick à ~1 ms, décalage de jog conservé
sous Beat Sync, lancement quantifié dynamique.

Rappel 0.8.4 : native AAudio, Bluetooth et sortie directe à faible latence, jog plus réactif.
