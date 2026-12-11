# Mapbox 3D map setup

1. Create a free account at https://account.mapbox.com and copy your PUBLIC token (starts with `pk.`).
2. Local build: paste it into `app/src/main/res/values/mapbox_access_token.xml`.
3. GitHub Actions: add a repository secret named `MAPBOX_ACCESS_TOKEN` (Settings > Secrets and variables > Actions).
   The workflow writes it into the same file before building.
4. Build and install. The app opens `MapboxActivity` (Mapbox Standard: 3D terrain, detailed 3D buildings, lighting).

The old MapLibre screen (`MainActivity`) is still in the code but is no longer the launcher.
