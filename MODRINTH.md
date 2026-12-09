# SharkMCP

<img src="https://github.com/SnakeStudios/SharkMCP/raw/main/modrinth.png" width="192" alt="SharkMCP">

SharkMCP is a Fabric client mod that gives an AI eyes and hands in Minecraft.
It runs a small MCP server on `127.0.0.1:8765` and exposes the client as tools:
where the player is, what they can see, what they carry, and what they can do.

The server only listens on localhost, so nothing is exposed to the network.

## What it can do

- **Read** — player state, inventory and containers, chat, scoreboard, tab list
  and the block or entity under the crosshair
- **Move** — smooth camera turns, WASD movement, jumping, sneaking and sprinting
- **Act** — attack, use, select hotbar slots, run commands, connect and disconnect
- **Inventory** — exact item data (names, lore, enchantments, attributes, NBT)
  and slot-level moves between the player and open containers
- **Screenshots** — JPEG captures scaled down to fit within 1280×720
- **Queue** — actions run one at a time; chat has its own queue; `stop` releases
  held inputs

## Requirements

- Minecraft **1.21.11** or **26.x**
- Fabric Loader **0.20.1+**
- [Fabric API](https://modrinth.com/mod/fabric-api)
- Java **21** for 1.21.11, Java **25** for 26.x

## Install

Download the jar for your Minecraft version and put it in `mods` together with
Fabric API. Launch the matching profile; the log prints:

```
SharkMCP listening on http://127.0.0.1:8765/mcp
```

## Connect an MCP client

The server speaks JSON-RPC over POST at `http://127.0.0.1:8765/mcp`, with no
SSE and no OAuth. Keep the port private; it has no authentication.

Some clients' `mcp add` shortcuts reject plain HTTP. Paste the config entry
directly instead.

**Claude Code** — `.mcp.json` in the project, or `~/.claude.json`:

```json
{
  "mcpServers": {
    "sharkmcp": {
      "type": "http",
      "url": "http://127.0.0.1:8765/mcp"
    }
  }
}
```

**Codex** — `~/.codex/config.toml`:

```toml
[mcp_servers.sharkmcp]
url = "http://127.0.0.1:8765/mcp"
```

**OpenCode 2** — `~/.config/opencode/opencode.json`:

```json
{
  "$schema": "https://opencode.ai/config.json",
  "mcp": {
    "servers": {
      "sharkmcp": {
        "type": "remote",
        "url": "http://127.0.0.1:8765/mcp",
        "oauth": false
      }
    }
  }
}
```

## License

[MIT](https://github.com/SnakeStudios/SharkMCP/blob/main/LICENSE) © Snake Studios
