# SharkMCP

<img src="modrinth.png" width="192" alt="SharkMCP">

SharkMCP is a Fabric client mod that lets an AI see and play a Minecraft
client. It runs a small MCP server on `127.0.0.1:8765` and exposes the client
as tools: where the player is, what they can see, and what they can do.

It exists so an assistant can operate the game the way a player would, instead
of guessing from a description. The server only listens on localhost. Nothing
is exposed to the network.

## What it can do

Reads happen immediately.

- `get_state` — position, look, health, hunger, xp, server, open screen, HUD
- `get_inventory` — the player's hotbar, main inventory, armor, offhand and
  cursor, plus open containers. Each section reports its capacity and empty
  count. Every entry has a numeric `slot` (its raw index inside that inventory)
  and, when the slot is part of the current menu, a `screenSlot` (the menu id
  that `move_item` accepts). The two are not interchangeable. The response also
  includes `syncId` and `revision`; pass them to `move_item` to reject a screen
  that changed. The player capacity covers hotbar, main, armor and offhand; the
  body and saddle equipment slots are not exposed. `detail` is `summary`,
  `normal` or `full`; `include_empty=false` omits empty slots. Normal items
  include id, count, both names, lore, enchantments, attributes, tags, rarity
  and durability; full adds customData, tooltip and raw NBT/components.
- `get_chat` — recent chat and game messages
- `get_scoreboard` — displayed objectives
- `list_commands` — commands the client may use
- `get_players` — the tab list
- `get_crosshair` — the block or entity under the crosshair

Everything else runs one at a time, in the order it was asked.

- `look` — turn the camera smoothly
- `move` — hold WASD, jump, sneak, or sprint for a duration
- `attack` and `use` — click, or hold, the crosshair target
- `move_item` — move items between the open container and the player inventory,
  or between any two menu slots, using the `screenSlot` ids from `get_inventory`.
  With `to` omitted it shift-clicks the whole stack; `count` needs an explicit
  `to` slot. Passing `syncId` and `revision` makes a stale screen fail safely.
- `click_slot` — raw inventory click: pick up or place, shift-click, swap with a
  hotbar slot, throw, or pickup-all. Use `screenSlot` ids, or `-999` to click
  outside and drop the cursor. The result reports what the cursor is holding.
- `hotbar` — select a slot
- `command` — run a server command, without the leading slash
- `connect`, `disconnect`, `reconnect` — the tool waits for the old session to
  close before reconnecting and accepts the server's resource packs automatically
- `close_screen` — close the open screen
- `set_hud` — hide or show the HUD
- `screenshot` — the framebuffer as a JPEG, scaled down to fit within 1280×720
  with the aspect ratio preserved
- `wait`, `stop`

`chat` has its own queue and does not wait behind other actions. `stop` drops
queued actions and releases held inputs. It does not touch the chat queue.

## Requirements

- Minecraft **1.21.11**, **26.1.2**, **26.2**, **26.3** or **26.4**
- Fabric Loader **0.20.1** or newer
- [Fabric API](https://modrinth.com/mod/fabric-api) for your Minecraft version
- Java **21** for the 1.21.11 jar, Java **25** for the 26.x jars. Building needs
  Java **25**, because that is what Fabric Loom and Stonecutter run on.

## Install

Each jar is built for one Minecraft version. Pick the one that matches your
game and put it in `mods` together with Fabric API:

```
sharkmcp-1.1.0+1.21.11.jar
sharkmcp-1.1.0+26.1.2.jar
sharkmcp-1.1.0+26.2.jar
sharkmcp-1.1.0+26.3.jar
sharkmcp-1.1.0+26.4.jar
```

Launch the matching profile. The log prints:

```
SharkMCP listening on http://127.0.0.1:8765/mcp
```

Point an MCP client at `http://127.0.0.1:8765/mcp`. It speaks JSON-RPC over
POST: `initialize`, `tools/list`, `tools/call`, and `ping`. No SSE, no OAuth.

## Build

```
./gradlew buildAndCollect
```

The versioned jars are written to `build/libs/1.1.0/`, one per Minecraft
version. `./gradlew test` runs the protocol, argument, action queue, and
screenshot tests on every version without launching Minecraft.

Stonecutter keeps one source tree. When editing version-specific code, run the
generated `Set active project to <version>` Gradle task first so the
preprocessor comments match the version you are editing.

GitHub Actions builds and tests every push and pull request. A push to `main`
publishes all five jars twice: on the `latest` release, which is replaced every
build, and on `v<version>` from `stonecutter.properties.toml`, which is
created once per version. Pushing a `v*` tag publishes that tag on its own.

## Publish to Modrinth

The publish script uploads one Modrinth version per built jar and skips version
numbers that already exist. It reads the token from `MODRINTH_TOKEN`,
`.modrinth-token`, or `~/.config/sharkmcp/modrinth-token`.

```
node scripts/publish-modrinth.mjs             # upload missing versions
node scripts/publish-modrinth.mjs --dry-run   # show what would be uploaded
node scripts/publish-modrinth.mjs --sync-project
```

`--sync-project` also updates the Modrinth project page from this README.
GitHub Actions runs the upload on every push to `main` and on `v*` tags; the
token is stored in the `MODRINTH_TOKEN` repository secret.

## License

[MIT](LICENSE) © Snake Studios
