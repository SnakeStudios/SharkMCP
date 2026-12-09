# SharkMCP

<img src="https://github.com/SnakeStudios/SharkMCP/raw/main/modrinth.png" width="192" alt="SharkMCP">

SharkMCP is a Fabric client mod that gives an AI eyes and hands in Minecraft.
It runs a small MCP server on `127.0.0.1:8765` and exposes the client as tools:
where the player is, what they can see, what they carry, and what they can do.

It exists so an assistant can operate the game the way a player would instead
of guessing from a description. The server only listens on localhost, so
nothing is exposed to the network.

## What it can do

Reads happen immediately.

- `get_state` — position, look, health, hunger, xp, server, open screen, HUD
- `get_inventory` — exact item data for the hotbar, main inventory, armor,
  offhand, cursor and open containers, including names, lore, enchantments,
  attributes, durability and NBT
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
  with stale-screen protection
- `click_slot` — raw inventory click: pick up, place, shift-click, swap, throw,
  or pickup-all
- `hotbar` — select a slot
- `command` — run a server command, without the leading slash
- `connect`, `disconnect`, `reconnect` — wait for the old session to close,
  then reconnect, accepting the server's resource packs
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
- Java **21** for 1.21.11, Java **25** for 26.x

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

## Connect an MCP client

Point an MCP client at `http://127.0.0.1:8765/mcp`. It speaks JSON-RPC over
POST: `initialize`, `tools/list`, `tools/call`, and `ping`. No SSE, no OAuth.

## Security

The server binds to `127.0.0.1` only and accepts local requests without
authentication. Keep the port private; do not expose it through a proxy or a
public tunnel.

## License

[MIT](https://github.com/SnakeStudios/SharkMCP/blob/main/LICENSE) © Snake Studios
