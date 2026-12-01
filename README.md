# PodHub

Appli Android perso pour centraliser ses podcasts : flux RSS, Patreon, YouTube (converti en MP3) et od3on.

## Sources

| Source | Fonctionnement |
|---|---|
| **Flux RSS** | URL du flux, identifiants HTTP optionnels pour les flux privés. |
| **Patreon** | Lien RSS privé fourni par Patreon (page du créateur → Audio / ⋯ → « Obtenir le lien RSS »). |
| **YouTube** | Chaîne (`@nom`, `/channel/UC…`), playlist ou vidéo. Les chaînes/playlists sont suivies via le flux Atom officiel ; chaque vidéo est convertie en MP3 sur le téléphone (yt-dlp + ffmpeg). « Partager » depuis l'appli YouTube vers PodHub fonctionne aussi. |
| **Odysee** | Chaîne (`odysee.com/@nom:x`) suivie via son flux RSS officiel (`odysee.com/$/rss/@nom:x`), écoute en streaming possible ; vidéo isolée ajoutée dans « Vidéos Odysee ». Téléchargement = audio extrait en MP3 par yt-dlp. |
| **Autres sites** | Tout site géré par yt-dlp (~1 800 : Dailymotion, Vimeo, Twitch, SoundCloud, Rumble, Arte, France TV, Bandcamp…). Chaîne/playlist = abonnement rafraîchi via yt-dlp ; vidéo = « Vidéos (autres sites) » + MP3. Un lien collé comme « Flux RSS » qui s'avère être une page web bascule automatiquement ici. |
| **Od3on** | Pas de RSS ni d'API publics. Navigateur intégré : on se connecte, on ouvre un post, on lance la lecture, puis « Récupérer l'audio » capte le fichier (ou le flux HLS) et le télécharge avec la session. |

## Fonctions

- Onglets Nouveautés / Abonnements / Téléchargés, mini-lecteur
- Lecture en arrière-plan (notification, écran de verrouillage, casque), reprise de position, vitesse 0,8×–2×, ±15/30 s
- Actualisation automatique toutes les 4 h, téléchargement auto par abonnement
- Menu ⋯ → « Mettre à jour yt-dlp » quand YouTube casse les téléchargements

## Compiler

JDK 17 et Android SDK (platform 35, build-tools 35) requis.

```
gradlew assembleDebug
```

APK : `app/build/outputs/apk/debug/app-debug.apk`

## Limites

- Télécharger depuis YouTube est contraire à ses CGU : usage personnel uniquement.
- La capture od3on dépend de la façon dont le site sert ses médias ; les lecteurs protégés par DRM ne sont pas récupérables.
- Les cookies od3on et Google gérés par le navigateur intégré (WebView) restent dans l'espace privé de l'appli, sans chiffrement supplémentaire.

## Sécurité des données

- Fichiers téléchargés dans l'espace privé de l'appli (invisibles en USB / gestionnaire de fichiers).
- Chiffrés par défaut (Tink, AES-256-GCM en flux segmenté), déchiffrés à la volée à la lecture ; interrupteur dans le menu ⋯. Clé maîtresse dans Android Keystore : désinstaller l'appli rend les fichiers illisibles (ils se retéléchargent).
- Mots de passe des flux et cookies YouTube importés chiffrés (AES-256-GCM) ; les cookies ne sont écrits en clair que le temps d'un appel à yt-dlp.
- Sauvegarde automatique Android désactivée.
