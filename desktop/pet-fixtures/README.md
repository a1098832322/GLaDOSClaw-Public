# Desktop Pet Test Components

These local fixtures are intentionally small and unverified. The same set is
bundled as the built-in default under `desktop/resources/pet-default/`. To test
replacement, import the three component directories from Settings >
Preferences > Desktop Pet:

- `engine/` - Sprite 2D renderer
- `skin-demo/` - demo robot skin with idle, wave, running, waiting, review,
  failed, dragged, locked, and disconnected actions
- `action-pack-demo/` - extra cheer and think actions targeting the demo skin

The importer accepts expanded directories, so no packaging step is required.
The PNG atlases are generated at build time and are ordinary RGBA PNG files.
