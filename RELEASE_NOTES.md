FLX4 Pocket 0.8.5

- Analyse rythmique multi-bandes pour la techno et la house (`|grid6`) : double filtre Butterworth (125 Hz sub + 360 Hz frappe de kick, bande attaque 125–360 Hz) qui isole l'attaque et la crête du kick sans être trompée par les pre-claps décalés, hi-hats, rumble ou lignes de basse offbeat.
- Tempo et grille stables sur toute la durée du morceau : détection multi-horizons sans repliement et balayage fin à ~1 ms (empêche aussi les morceaux techno 140+ BPM de basculer à moitié tempo, et ignore les intros sans kick pour le verrouillage d'octave).
- Recalage au jog conservé sous Beat Sync : corriger un kick à l'oreille ou au doigt (jog bend, scratch, drag sur la waveform, boutons bend, ou micro-calage à l'arrêt) garde votre décalage de phase verrouillé avec le master au lieu de vous redécaler dès que vous lâchez le jog ; un nouvel appui sur SYNC réaligne grille sur grille.
- Lancement quantifié dynamique qui suit les variations de tempo du master pendant l'attente du temps, et protection du TAP manuel contre l'écrasement par l'analyse en arrière-plan.
