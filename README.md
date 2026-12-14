# NoLag Sensors

Petit service Android sans interface, piloté par le module KernelSU « Galaxy NoLag Gaming ».
Il lit en continu les capteurs choisis (gyroscope par défaut) à la cadence demandée, ce qui
garde le gyroscope actif et rapide pour les jeux. Rien n'est envoyé hors du téléphone,
sauf si un `host` et un `port` UDP sont fournis.

Compilation : voir le workflow `.github/workflows/build.yml` (onglet Actions de GitHub),
l'APK `nolag-sensors.apk` est disponible dans les artefacts du workflow.
