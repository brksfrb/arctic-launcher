# Arctic Client Server API (`arctic:api` v1)

Servers (Paper, Spigot, Velocity, BungeeCord, Fabric, or `basalt-server`) can integrate with Arctic Client using standard Minecraft **Plugin Messaging** with plain UTF-8 JSON — no SDK required.

Arctic Client also includes a built-in read-only compatibility listener for **Lunar Client Apollo** (`lunar:apollo`) for Waypoints, Cooldowns, Notifications, Team Members, and Mod Settings.

## Detecting Arctic Client
Register the `arctic:hello` channel on your server. When an Arctic Client player joins, the client sends a JSON payload on `arctic:hello`:
```json
{"version": "1.0.0", "launcher": "arctic", "api": 1}
```

## Sending Commands (`arctic:api`)
Send UTF-8 JSON payloads (up to 64 KB) from server → client on plugin channel **`arctic:api`**. All state automatically resets when the player disconnects or switches servers.

### 1. Mod Restrictions
Temporarily disable specific mods while on your server:
```json
{"type": "mods", "disable": ["waypoints", "freelook", "zoom", "tnt_timer"], "enable": []}
```
Set `"reset": true` to clear previous restrictions first.

### 2. Server Waypoints
```json
{"type": "waypoint_add", "id": "koth", "name": "KOTH", "x": 120, "y": 64, "z": -40, "dim": "minecraft:overworld", "color": "#FDE047"}
{"type": "waypoint_remove", "id": "koth"}
{"type": "waypoint_clear"}
```

### 3. Custom Cooldowns (Cooldowns HUD)
```json
{"type": "cooldown_add", "id": "dash", "label": "Dash", "duration_ms": 8000}
{"type": "cooldown_remove", "id": "dash"}
{"type": "cooldown_clear"}
```

### 4. Teammate Markers
```json
{"type": "teams_update", "members": [{"uuid": "00000000-0000-0000-0000-000000000001", "name": "Alex", "x": 10, "y": 64, "z": 20, "dim": "minecraft:overworld", "color": "#86EFAC"}]}
{"type": "teams_clear"}
```

### 5. Notifications & Rich Presence
```json
{"type": "notify", "title": "Event", "message": "KOTH starts in 30 seconds!"}
{"type": "presence", "details": "BedWars 4v4", "state": "In Game"}
```
