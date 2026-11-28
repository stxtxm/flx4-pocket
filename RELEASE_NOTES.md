FLX4 Pocket 0.8.3

- Latence audio fortement réduite sur Pixel 9a et interfaces USB (DDJ-FLX4) grâce au moteur natif AAudio bas niveau (`SCHED_FIFO`, négociation EXCLUSIVE/SHARED et attributs USB Android 14+).
- Beat Sync + Quantize fidèle à rekordbox : lancement calé à l'échantillon près sur le prochain beat du master sans couper le premier kick, grille recalée sur l'attaque du kick et réponse immédiate des boutons SYNC/MASTER.

- **Plus de saut du premier kick** : quand tu lances un deck synchronisé, le kick démarre
  exactement sur le beat du master au lieu de sauter un demi-temps.
- **Correction de grille inter-pistes supprimée** : `phaseLockToKick` corrélait les waveforms de
  deux morceaux différents, ce qui décalait la grille au hasard. Supprimé ; la correction intra-piste
  (`alignGridToKick`) est conservée.
- **Phase tracking proportionnel** : au lieu de sauts durs à chaque bloc, le deck rattrape le master
  avec un pitch bend doux (±2 %, gain 1.5×). Plus de flam, plus de peigne de crossfade.
- **Lancement quantisé près du kick** : PLAY ou CUE près du kick du master (phase ≥ 0.92) laisse
  le transitoire d'attaque intact au lieu de couper le début.
- **SYNC sur un deck en lecture** : alignement immédiat sur la phase du master, plus besoin
  d'attendre que le master joue.

Rappel de 0.8.1 : master à l'arrêt aligné, fondue de 12 ms au pressing, loop points suivent la
correction de grille.
