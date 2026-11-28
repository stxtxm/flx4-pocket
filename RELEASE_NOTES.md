FLX4 Pocket 0.8.4

- Beat Sync haute précision sur l'attaque du kick (`|grid5`) : analyse fine à ~1 ms (`BpmAnalyzer`) qui isole la frappe du kick et cale la grille exactement sur le front montant initial avant le sub, et correction d'offset PTS du décodeur MP3/AAC dans `AudioSource` pour supprimer tout décalage résiduel.
- Lancement quantifié plus strict : tolérance réduite à 3 ms (`0.006` temps) pour éviter tout double-kick lorsque PLAY est pressé juste après le temps du master.
- Jogs plus réactifs et précis pour recaler le son à l'oreille (bend plus franc et soutenu, dispatch MIDI direct non bloqué par les LEDs/toasts).
- Latence réduite en Bluetooth et sur le haut-parleur / jack du téléphone grâce au sondage AAudio par profil (`PROFILE_DIRECT`, `PROFILE_BLUETOOTH`, `USAGE_GAME` basse latence Android 13+, démarrage sur 1 burst et réduction immédiate du buffer au callback #8).
