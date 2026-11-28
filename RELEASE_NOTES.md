FLX4 Pocket 0.7.9

Latence et réactivité, sans toucher à la stabilité audio :

- Le bloc de rendu passe de 128 à 64 frames (la capacité du tampon et ses paliers de sécurité
  restent exactement les mêmes) : un ordre du jog, de PLAY ou de CUE est entendu jusqu'à 1,4 ms plus tôt.
- Après un underrun, le tampon ne reste plus gonflé jusqu'à la fin du set : il redescend d'un bloc
  après 30 s sans coupure pendant le jeu, et remonte immédiatement (avec un plancher permanent) si
  la taille plus petite coupait à nouveau.
- Le mixeur USB est demandé en float puis, si Android ne donne le chemin `fast` qu'au 16 bits,
  réouvert en PCM 16 bits plutôt que de perdre ~60 ms dans le mixeur normal.

Ce que la version 0.7.8 avait déjà apporté :

- SYNC avec une loop active : le premier kick de la loop tombe sur celui du master et y reste à
  chaque boucle ; avec Q, une loop hors grille est requantizée.
- Plus de « contre-temps » : les grilles posées sur un charleston par l'analyse sont décalées d'un
  demi-beat sur le kick au moment du SYNC.
- Jogs : relâcher un scratch pose la tête exactement où la main s'arrête, SHIFT + jog cherche par
  pas de 20 ms, le vinyl mode est forcé à la connexion.
- Mixer : potards, faders, crossfader et tempo faders sont restaurés à l'ouverture, et la première
  position envoyée par le FLX4 est adoptée directement.
