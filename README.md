# XaeroNav

[![CurseForge Downloads](https://img.shields.io/curseforge/dt/1677485?logo=curseforge&style=flat)](https://www.curseforge.com/minecraft/mc-mods/xaeronav)
[![Modrinth Downloads](https://img.shields.io/modrinth/dt/cCo2cAHW?logo=modrinth&style=flat)](https://modrinth.com/mod/xaeronav)

English | [日本語](README.ja.md)

A client-side Minecraft mod that finds a route you can actually walk to a destination, then draws
it in the world, on Xaero's World Map, and on Xaero's Minimap. The top of the screen tells you
where to go next.

![Route drawn on Xaero's World Map](docs/images/map-image.png)

## Quick start

After [installation](#installation), start navigating in three steps:

1. Right-click your destination on Xaero's World Map (or Diorama's world map) and select "Navigate Here".
2. Once the route appears, follow the line and the guidance at the top of the screen.
3. Run `/xaeronav clear` when you want to stop navigating.

Finding a route can take a little time. "Finding a route…" at the top of the screen means the search
is still running. For distant destinations, the computed section is shown first and extended as you move.

You move, dig, and place blocks yourself.
Without a map mod installed, set a destination with `/xaeronav goto <x> <y> <z>`.

## Installation

- A Java heap of at least 2 GB, the official launcher's default. Below 2.5 GB the navigation graph
  covers a smaller area (see [Known limitations](#known-limitations))
- Client-only. Nothing to install on the server. If the Forge jar is accidentally placed in a
  dedicated server's `mods` folder, it has no server-side feature and does not block startup.
- MIT licensed

1. Install [Forge](https://files.minecraftforge.net/), [NeoForge](https://neoforged.net/),
   or [Fabric](https://fabricmc.net/) for your Minecraft version. Fabric also needs
   [Fabric API](https://modrinth.com/mod/fabric-api). See "Supported Minecraft versions and loaders" below
   for the required versions.
2. Download the jar for your loader and Minecraft version from
   [CurseForge](https://www.curseforge.com/minecraft/mc-mods/xaeronav),
   [Modrinth](https://modrinth.com/mod/xaeronav), or
   [GitHub Releases](https://github.com/Narcissus-tazetta/XaeroNav/releases) and drop it into your
   `mods` folder. Jars are named `xaeronav-<version>-<loader>-<minecraft version>.jar`, for example
   `xaeronav-0.3.0-fabric-1.20.1.jar`.
3. For map integration, also install Xaero's World Map and/or Xaero's Minimap (optional).
   See "Supported Xaero versions" below for the required versions.
   [Diorama](https://modrinth.com/mod/diorama-map) (0.8.1 or later) is supported too; see
   "Diorama integration" below for what it covers.

<details>
<summary>Supported Minecraft versions and loaders</summary>

- Minecraft 26.4.1, on Forge 68.0.0+ or Fabric (Fabric Loader 0.20.0+ and Fabric API 0.169.4+).
  Both jars also run on Minecraft 26.4 (Forge 67.0.5+)
- Minecraft 26.3, on NeoForge 26.3.0.119+, Forge 66.0.9+, or Fabric (Fabric Loader 0.19.0+ and Fabric API 0.161.0+)
- Minecraft 26.2, on NeoForge 26.2.0.88+, Forge 65.1.3+, or Fabric (Fabric Loader 0.19.0+ and
  Fabric API 0.161.0+)
- Minecraft 26.1.2, on NeoForge 26.1.2.112+, Forge 64.1.3+, or Fabric (Fabric Loader 0.19.0+ and
  Fabric API 0.155.3+). The Fabric jar also runs on Minecraft 26.1 and 26.1.1
- Minecraft 1.21.11, on NeoForge 21.11.45+, Forge 61.2.1+, or Fabric (Fabric Loader 0.17.3+ and
  Fabric API 0.141.6+)
- Minecraft 1.21.10, on NeoForge 21.10.64+, Forge 60.1.15+, or Fabric (Fabric Loader 0.17.0+ and
  Fabric API 0.138.4+). The Fabric jar also runs on Minecraft 1.21.9 (Fabric API 0.134.1+)
- Minecraft 1.21.8, on NeoForge 21.8.54+, Forge 58.1.22+, or Fabric (Fabric Loader 0.16.13+ and
  Fabric API 0.136.1+). The Fabric jar also runs on Minecraft 1.21.6 and 1.21.7 (Fabric API 0.128.2+)
- Minecraft 1.21.5, on NeoForge 21.5+, Forge 55.0.24+, or Fabric (Fabric Loader 0.16.10+ and
  Fabric API 0.128.2+)
- Minecraft 1.21.4, on NeoForge 21.4+, Forge 54.1.5+, or Fabric (Fabric Loader 0.16.9+ and
  Fabric API 0.119.4+)
- Minecraft 1.21.3, on NeoForge 21.3+, Forge 53.1.2+, or Fabric (Fabric Loader 0.15.11+ and
  Fabric API 0.114.1+)
- Minecraft 1.21.1, on NeoForge 21.1.228+, Forge 52.1.16+, or Fabric (Fabric Loader 0.15.11+ and
  Fabric API 0.102.0+). The NeoForge and Fabric jars also run on Minecraft 1.21, with NeoForge 21.0+ or
  Fabric API 0.102.0+
- Minecraft 1.20.6, on NeoForge 20.6+, Forge 50.2.1+, or Fabric (Fabric Loader 0.15.11+ and
  Fabric API 0.100.8+). The Fabric jar also runs on Minecraft 1.20.5 (Fabric API 0.97.8+)
- Minecraft 1.20.4, on NeoForge 20.4+, Forge 49.1.10+, or Fabric (Fabric Loader 0.15.11+ and
  Fabric API 0.97.3+). The Fabric jar also runs on Minecraft 1.20.3 (Fabric API 0.91.1+)
- Minecraft 1.20.2, on NeoForge 20.2.93+, Forge 48+, or Fabric (Fabric Loader 0.15.11+ and Fabric API 0.91.6+)
- Minecraft 1.20.1, on Forge 47.4.23+ or Fabric (Fabric Loader 0.15.11+ and Fabric API). The jars also
  run on Minecraft 1.20, with Forge 46+ or Fabric API 0.83.0+
- Minecraft 1.19.2, on Forge 43+ or Fabric (Fabric Loader 0.15.11+ and Fabric API 0.77.0+)
- Minecraft 1.18.2, on Forge 40+ or Fabric (Fabric Loader 0.15.11+ and Fabric API 0.77.0+)
- Minecraft 1.16.5, on Forge 36.2.39+ or Fabric (Fabric Loader 0.15.11+ and Fabric API 0.42.0+).
  Runs on Java 8

</details>

<details>
<summary>Supported Xaero versions</summary>

Minimum versions: World Map 1.44.2 / Minimap 26.4.2 on 1.21.1, 1.21.4, 1.21.5 and 1.20.4,
World Map 1.46.0 / Minimap 26.5.0 on 26.1.2, 1.21.11, 1.21.10, 1.21.8, 1.20.1, 1.19.2, 1.18.2 and 1.16.5,
World Map 1.46.1 / Minimap 26.5.1 on 26.2, World Map 1.46.4 / Minimap 26.5.3 on 26.3,
World Map 1.47.6 / Minimap 26.6.5 on 26.4 and 26.4.1 (on Forge 67.0.6+, World Map 1.47.8 / Minimap 26.6.7).
World Map 1.40.6 / Minimap 25.3.5 on 1.21.3.
Xaero no longer updates its mods for some versions, so there the last releases work:
World Map 1.39.12 / Minimap 25.2.10 on 1.20.2, 1.20.5 and 1.20.6 (Forge: Minimap 25.2.12),
World Map 1.39.10 / Minimap 25.2.7 on 1.21.6, World Map 1.39.12 / Minimap 25.2.10 on 1.21.7,
World Map 1.39.17 / Minimap 25.2.15 on 1.21.9.
On 1.21 and 1.20.3 (Fabric) the current World Map works, but the last Minimap for them is 25.3.2,
which the current World Map refuses to run with. To use both there, take World Map 1.41.2 with
Minimap 25.3.2.

</details>

## Troubleshooting

| Problem | What to check |
|---|---|
| No route appears immediately after choosing a destination | "Finding a route…" at the top of the screen means the search is running. If no route appears after that, see the bug-report instructions below. |
| The route stops short or becomes a dotted line | Detailed searches cover loaded chunks. Check your render distance. Long-distance guidance needs Xaero's map data and is unavailable in unexplored areas. See [Known limitations](#known-limitations). |
| CPU load is too high | Set `routingMode` to `BALANCED` or `LIGHT` in [Configuration](#configuration). `LIGHT` can add small detours. |
| Routes include digging or placing blocks | Set `diggingEnabled = false` and `bridgingEnabled = false` in [Configuration](#configuration) to exclude those moves. |
| "Navigate Here" is missing from the map | Check that Xaero's World Map (or Diorama) and XaeroNav are installed and meet "Supported Xaero versions" above (Diorama: 0.8.1 or later). If an integration switches off, chat shows the reason. |

## What it does

Routes are found with A* over the actual terrain, not by straight-line distance. The move set
covers walking, climbing, descending, swimming, riding a boat or a minecart, ladders and vines,
jumping gaps of 1 to 3 blocks, digging, and placing blocks to bridge a gap.

Blocks placed to bridge a gap are budgeted against **how many you actually carry**. A route that
needs more than you have is only offered when there is no other way through, and the HUD says how
many are missing. When a route would eat most of your stack, a slightly longer path that places
fewer blocks wins.

Each segment is colored by what you do there. Blocks that need digging are highlighted through
walls, and the next one to dig gets an outline. Colors also flag trouble ahead: digging next to
lava, digging that lets water flow in, a void below, a swim longer than your breath, a fall that
deals damage when those are allowed.

Long distances are handled in stages. Beyond the loaded chunks a coarse route is drawn from
Xaero's map data, and the detailed search is stitched onto it one segment at a time. The loaded area
itself is turned into a navigation graph in the background, built from the same moves the search
uses, so the search aims straight at the destination instead of detouring through the coarse
route's waypoints. That also covers dimensions where several floors stack at the same XZ, like the
Nether. [How routing works](docs/how-routing-works.md) walks through all of this in detail. If you are
underground and the destination is on the surface, the route heads for the nearest cave mouth or
cliff first instead of digging straight up under the target. Dimensions without a sky are the
exception; there is no surface to aim for.

XaeroNav remembers the rails you have seen in each world and dimension. When you carry a minecart,
or one is already sitting on the rails, routes can ride them, even on rails outside your render
distance. The HUD tells you where to get on and when to get off.

While riding a horse, donkey, mule, skeleton horse, zombie horse or camel, the route stays on ground
your mount can walk and jump, keeps out of water, and tells you where to jump. If the way on needs
you to get off, the HUD says where. While riding a nautilus, routes follow the water.

Under a roof or in the Nether, gliding with an elytra switches to a 3D aerial path that avoids
terrain, with its own deviation threshold and recalculation interval (see
[Setting a destination](#setting-a-destination) for open sky). Recalculation is deliberately lazy while
walking, so drifting a few blocks off the line does not redraw it and the guidance stays still.

Without Xaero installed, only the map drawing and the right-click menu go away. In-world rendering
and the HUD work as usual.

### Diorama integration

With [Diorama](https://modrinth.com/mod/diorama-map) 0.8.1 or later installed you get:

- "Navigate Here", adding stops and clearing the route from the world map's right-click menu (on the
  ground and on waypoints)
- The route drawn on the world map and the minimap
- The destination and stops shown as temporary Diorama waypoints

Long-distance guidance uses Xaero's map data, so with Diorama alone XaeroNav guides you within
loaded chunks and extends the route as you move. It works wherever Diorama is published: Fabric
1.20.1, 1.21 to 1.21.11 and 26.1 to 26.3, NeoForge 1.21.1 to 26.3, and Forge 1.20.1.

## Setting a destination

| Method | Action |
|---|---|
| World map | Right-click empty space on the map → "Navigate Here" |
| Waypoint | Right-click a waypoint → "Navigate Here" |
| Keybind | "Navigate to the block you are looking at" (unbound by default) |
| Command | `/xaeronav goto <x> <y> <z>` |
| Chat | Click coordinates posted in chat |

When three numbers appear in chat, like `90 64 -120`, `90, 64, -120` or `x:90 y:64 z:-120`, they become an
underlined link that sets the destination when clicked. Only coordinates whose Y fits the height of the world
you are in are linked, and links added by other mods or the server are left alone. A setting turns Shift+click
into adding a stop instead (off by default, so Shift+click also sets the destination).

![Right-click menu on Xaero's World Map showing "Navigate Here"](docs/images/how-to-use.png)

The map's height over a forest is the top of the trees, but when you point at a natural tree or a
huge mushroom the destination becomes the ground at its foot (leaves you placed yourself and houses
built on trees are left as they are).

Taking off with an elytra switches the guidance on its own. Under a roof or in the Nether it
computes a terrain-avoiding aerial path and shows it as a light-blue line; under open sky it puts a
light beam where you should land. As soon as you touch down it goes back to walking navigation
toward the same destination. Riding a harnessed happy ghast (1.21.6 and later) gives the same
guidance, with aerial paths kept to gaps wide enough for the ghast.

However you set it, the destination is marked on Xaero's maps, so you can tell where you are
headed without following the line to its end. With Xaero's Minimap installed it is registered as a
temporary Xaero waypoint: upright on a rotating minimap, pinned to the edge with a distance
readout once it goes off screen, and visible in the world like any other waypoint. It is never
written to disk and disappears when you clear the route. Without the minimap, XaeroNav draws its
own pin on the world map, which keeps the same on-screen size however far you zoom out. With Diorama
the destination is registered as a temporary Diorama waypoint in the same way.

Clear the route with `/xaeronav clear` or its keybind.

### Stops

Once a destination is set, the right-click menus on the map and on waypoints let you add places to
visit on the way (up to 10).

| Option | What it does |
|---|---|
| Add as Stop (Insert) | Keeps the destination and slots the stop in where it adds the least detour |
| Make This the Final Destination | Adds it after the current destination, which becomes a stop. Use it to visit places in the order you pick |
| Remove This Stop | Shown when you right-click a stop's marker |

Stops appear on the map as numbered light-blue markers, and the HUD shows which stop you are heading
to. The map shows the way on through every stop to the destination, and once the route reaches the
next stop, the path beyond it appears in the world too, so the line carries on past the stop. When you reach a stop, or reach a later one first, guidance moves on to the next point.
"Navigate Here" and "Clear Route" replace or clear the stops too. Stops are not saved and are gone
when you leave the world.

### Trains (Minecraft Transit Railway, Create)

With [Minecraft Transit Railway](https://modrinth.com/mod/minecraft-transit-railway) (MTR) or
[Create Railways Navigator](https://modrinth.com/mod/create-railways-navigator) (CRN, for Create trains) installed,
XaeroNav asks them for directions in the background when the destination is 200 blocks or more away in a straight
line. If the train is faster than walking, a suggestion appears in chat and in the HUD; click "Go by train" in chat or
run `/xaeronav transit` to switch. If you do nothing, the walking route stays. With both installed, the faster answer
is suggested.

| When | Guidance |
|---|---|
| After switching | A walking route to the platform, with the line and the time until departure in the HUD |
| On the train | The walking route is paused and the HUD shows where to get off |
| After getting off | Directions are fetched again from where you are, leading to the next platform or to your destination |

MTR gives no answer when the start or the destination is more than 500 blocks from every platform, so no suggestion
appears. It also needs MTR's map web server (`webserverPort`) enabled on the server; if it is not, a chat message says
so once. Escalators are only used in the direction they move.

For Create trains, CRN 0.10 or later is needed on both the server and the client; Create alone does not share train
schedules with the client. XaeroNav uses the station nearest to the start and the one nearest to the destination,
guides you to the station block, and counts you as riding while you sit in a seat on the train.

### Create Aeronautics vehicles

With [Create Aeronautics](https://modrinth.com/mod/create-aeronautics) (NeoForge 1.21.1) installed, sitting in a seat
of a vehicle or standing on it changes the guidance:

| When | Guidance |
|---|---|
| On the ground, with Offroad wheels | The route stays on ground as wide as the car, climbs or drops one block at a time, keeps out of water, and says where to get out and walk when the car cannot go on |
| On the ground, without wheels | A walking route from the ground below you |
| In the air | The same guidance as gliding with an elytra; it goes back to ground guidance after landing |

The car width is measured from where the wheels are, up to 7 blocks. Wider cars get a walking route and a HUD note;
set `vehicleWidthBlocks` (also in the settings screen) to choose the width yourself. Routes never jump, dig or place
blocks while driving, and a car is treated as a square as wide as it is, so it may need room to turn where the route
bends sharply.

### Commands

| Command | What it does |
|---|---|
| `/xaeronav goto <x> <y> <z>` | Set the destination |
| `/xaeronav via add <x> <y> <z>` | Add a stop (order picked automatically) |
| `/xaeronav via append <x> <y> <z>` | Add a stop at the end |
| `/xaeronav via list` | List the stops and the destination |
| `/xaeronav via remove <number>` | Remove a stop |
| `/xaeronav transit` | Switch to the suggested train route (Minecraft Transit Railway, Create Railways Navigator) |
| `/xaeronav allow` | Go past the "Strict limits" for the current destination only, when the chat asks (same as clicking `[Allow]`) |
| `/xaeronav clear` | Clear the route |
| `/xaeronav version` | Print the running build (include this in bug reports) |
| `/xaeronav debug` | Print the current state for a bug report (versions, dimension, seed, position, destination, route, Xaero hooks, key settings); also copied to the clipboard and written to `latest.log` |
| `/xaeronav debug probe` | Measure toward the current destination: Xaero map data around you, the long-distance route summary, and what the detailed search reached and why it stopped (the aerial route while gliding) |

Neither replans the route, so navigation is unaffected. The `/xaeronav debug` output includes your
coordinates and the world seed — review it before posting it publicly.

### Keybinds

All unbound by default (`Options → Controls → XaeroNav`).

| Action | Purpose |
|---|---|
| Navigate to the block you are looking at | Main way to set a destination without Xaero installed |
| Clear route | |
| Toggle HUD | Show or hide the on-screen guidance (persisted to the config file) |
| Open config screen | Edit `config/xaeronav-client.toml` via GUI |

## Route colors

Movement:

| Color | Meaning |
|---|---|
| Green | Walking (also riding a horse, camel or car) |
| Yellow | Climbing up |
| Blue | Climbing or stepping down |
| Dark blue | Swimming |
| Light cyan | Riding a boat (a boat-shaped outline marks where to place it) |
| Light gray | Riding a minecart |
| Purple | Ladder or vine |
| Pink | Jumping a gap |
| Orange | Digging (target block outlined) |
| Cyan | Bridging with placed blocks |
| Teal | Fall softened by placing water at the last moment (MLG) |

Warnings:

| Color | Meaning |
|---|---|
| Red | Adjacent to lava |
| Magenta | Void below |
| Light blue | Digging lets water flow in |
| Reddish pink | Swim segment with no breath left |
| Orange-red | Fall that deals damage |
| Pale orange | Sneaking across a magma block |

A warning color always wins over the movement color for that segment, so a dangerous step never
looks like an ordinary one.

Other markings:

| Color | Meaning |
|---|---|
| Off-white | Dotted line for a stretch with no known route, heading toward the unexplored destination |
| Amber | Coarse waypoint chain for a long-distance route |
| Sky blue | Aerial path while gliding under a roof or in the Nether |
| Pale yellow beam | Where to land while gliding under open sky |
| Red pin | The destination, drawn by XaeroNav when Xaero's Minimap is not installed |

## Configuration

`config/xaeronav-client.toml`, or the "Config" button in the Mods list.

<details>
<summary>Pathfinding settings [pathfinding]</summary>

### `[pathfinding]`

| Key | Default | Description |
|---|---|---|
| `diggingEnabled` | `true` | Allow digging in routes |
| `bridgingEnabled` | `true` | Allow placing blocks to bridge gaps or climb cliffs |
| `lavaBridgingEnabled` | `true` | Allow bridging over lava (also requires `bridgingEnabled`; last resort when no route avoiding lava exists) |
| `jumpGapEnabled` | `true` | Allow jumping gaps up to 3 blocks wide |
| `avoidRiskyJumps` | `true` | Avoid jumps over the void or a fatal drop (opened only when no way around exists at all) |
| `blockBudgetEnabled` | `true` | Cap the total blocks a route may place at how many you carry (lifted when no route fits, with a shortage warning; never applied in creative) |
| `blockBudgetReserve` | `0` | Blocks held back from that budget |
| `mountLeaveBehindTicks` | `200` | While riding a horse, camel or car (Create Aeronautics), extra cost (ticks, 20 per second) on routes that get off and leave it behind; detours up to this long stay mounted |
| `vehicleWidthBlocks` | `0` | Car width in blocks for Create Aeronautics (1 to 7). `0` measures it from the wheels |
| `fallDamageToleranceEnabled` | `false` | Allow descents that deal fall damage (up to 1/3 of health at search time; with a water bucket, MLG descents are also considered) |
| `strictLimits` | `false` | Never loosen the limits on bridge length, time underwater, fall damage, risky jumps and carried blocks, even when there is no other way. `false` loosens them only when no route fits and shows the result with warnings; `true` shows no route, says no way exists within the limits, and asks in your own chat whether to go past them for that destination only |
| `deepLookAheadEnabled` | `true` | Keep extending the route ahead as far as loaded chunks allow while walking |
| `costToGoGuideEnabled` | `true` | Guide the detailed search with a cost-to-go estimate. This builds a navigation graph of the loaded area in the background and aims straight at the destination (uses spare CPU cores and up to about 270 MB, or about 150 MB when the Java heap limit is below 2.5 GB); until the graph is ready, the coarse route's estimate is used. `false` falls back to straight-line distance |
| `routingMode` | `AUTO` | Balance between CPU load and route precision while walking. `AUTO` picks by the number of CPU threads: `QUALITY` with 5 or more, `BALANCED` with 3–4, `LIGHT` with 2 or fewer (the log and the settings tooltip say which). `QUALITY` rebuilds the navigation graph every 8 blocks walked, `BALANCED` every 48 blocks (much less CPU, nearly the same routes), `LIGHT` every 96 blocks on a single thread (least CPU; small detours may increase slightly). The overall way and route reviews are the same in every mode. Also in the settings screen |
| `guideEdgeCache` | `AUTO` | Keep the edges that cross sections while the navigation graph's guide is rebuilt. `ON` cuts that work's CPU by about 7% and uses up to about 40 MB more memory; routes are exactly the same as `OFF`. `AUTO` turns it on when the Java heap limit is 2.5 GB or more. Also in the settings screen |
| `maxBridgeRunBlocks` | `96` | How many consecutive blocks a bridge over open air can run before it's abandoned for a detour (`0` = unlimited) |
| `maxLavaBridgeRunBlocks` | `30` | Same, but specifically for bridges over lava (`0` = unlimited) |
| `maxVoidBridgeRunBlocks` | `96` | Same, but specifically for bridges over the bottomless void (`0` = unlimited; the default matches the 47-81 block gaps measured between End islands) |
| `maxSubmergedTicks` | `250` | How many ticks a route may keep your head underwater (`0` = unlimited) |
| `deviationThresholdBlocks` | `4.0` | Recalculate once you're this far from the line; higher keeps the line steadier |
| `arrivalRadiusBlocks` | `3.0` | Distance counted as "arrived" |
| `groundLevelY` | `60` | Y level and above, with open sky, counted as "surface" (basis for surface-first routing; inactive in dimensions without sky) |
| `flightRoutingEnabled` | `true` | Compute an aerial path while gliding/flying (`false` reverts to a straight line to the destination) |
| `elytraFlyingMinGroundClearanceBlocks` | `4` | Minimum height above ground (or water) before an elytra glide counts as flying. A glide must also last half a second, so bouncing on a jump does not throw the route away |
| `flightClearanceDetourBlocks` | `12` | How many blocks of detour a tight passage is worth avoiding (`0` disables this) |
| `additionalDiggableBlocks` | `[]` | Extra block IDs allowed to dig (e.g. modded terrain blocks; example: `"minecraft:cobblestone"`) |
| `additionalForbiddenBlocks` | `[]` | Extra block IDs forbidden to dig; takes priority over the list above (example: `"minecraft:diamond_ore"`) |

By default, digging only allows naturally generated terrain: stone, dirt, sand, ores, leaves,
netherrack and so on. Processed blocks such as cobblestone, stone bricks and planks are never dug,
neither are blocks with an inventory, and anything unrecognized is treated as not diggable.

</details>

<details>
<summary>Display settings [display]</summary>

### `[display]`

| Key | Default | Description |
|---|---|---|
| `hudEnabled` | `true` | On-screen guidance at the top of the screen |
| `straightLineEnabled` | `true` | Show a dotted line to the destination for stretches with no known route |
| `goalMarkerEnabled` | `true` | Mark the destination on Xaero's maps (a temporary waypoint with the minimap installed, otherwise a pin drawn by XaeroNav) |
| `chatCoordinateLinksEnabled` | `true` | Turn coordinates in chat into links that set the destination when clicked |
| `netherShortcutHintEnabled` | `true` | For far Overworld destinations, show the equivalent Nether distance (1/8) in the HUD |
| `transitSuggestionsEnabled` | `true` | Suggest a train when Minecraft Transit Railway or Create Railways Navigator finds one faster than walking |
| `chatCoordinateShiftViaEnabled` | `false` | Shift+clicking a coordinate link adds it as a stop instead of replacing the destination |

</details>

## Known limitations

- The search only covers loaded chunks and stops at the expanded-node cap. A far destination gets
  a route that ends partway and continues as a dotted line toward the destination. The rest is
  computed as you go, and the HUD says so.
- Search range is capped by Minecraft's render distance (render distance 8 means 128 blocks).
  Chunks the server hasn't sent can't be read, and vanilla has no packet to request them. If
  long-distance guidance keeps cutting off, raise your render distance.
- Long-distance routing depends on Xaero's map data, so it isn't available without Xaero installed
  or in areas you haven't visited yet. It falls back to computing from loaded chunks only.
- While gliding with an elytra, the HUD shows the direct distance to the destination and upcoming
  climbs. Under open sky (Overworld and End) the mod puts a light beam where you should land instead of
  drawing an aerial path, and the HUD shows an arrow toward it and the distance.
- Routes don't cross dimensions. Going between the Overworld and the Nether carries the destination and
  stops over to the other side's coordinates (the same conversion a portal uses), and returning restores the
  exact original ones. Where to build or take a portal is up to you. Reaching the converted destination keeps
  the guidance until you go through a portal or clear it. Any other dimension change clears the destination.
- Map integration hooks into Xaero's internals. If a newer Xaero changes them, only that part
  switches off; XaeroNav says which part in chat once per session, and in-world rendering and the
  HUD keep working.
- Map data that [Xaero's Maps: Multiplayer+](https://github.com/alinco8/XaerosMaps-MultiplayerPlus)
  downloads from a server is read like any other Xaero map data, so long-distance routing uses it
  (checked on NeoForge 1.21.1). With Xaero's cave mode on, the surface map isn't written, so there
  is nothing to share or route over.
- Surface-first routing doesn't work in dimensions without a sky (Nether, the End).
- The navigation graph covers up to 224 blocks around you, or 160 when the Java heap limit is below
  2.5 GB, and never more than your render distance. It ignores block changes it hasn't rebuilt yet;
  it is rebuilt as you walk and when a search stops making progress. Rebuilding keeps about half of
  your CPU cores busy for up to about 2 seconds every 8 blocks you walk (every 48 blocks with
  `routingMode = BALANCED`, every 96 blocks on one core with `LIGHT`; `AUTO` uses `BALANCED` or `LIGHT` on PCs
  with 4 or fewer threads).
- A Java heap below 2 GB is not supported. The game itself can run out of memory there.

### Bug reports and further reading

**[How routing works →](docs/how-routing-works.md)** A walkthrough of how the route is found and
kept up to date, from the coarse map down to each step.

Contributor-facing design contracts are collected in the
[architecture decision records](docs/architecture/README.md).

This is still a 0.x release, and routing is the part still worth stress-testing. If a route detours,
stops short, never appears, or sends you somewhere you cannot follow, run
`/xaeronav debug` and `/xaeronav debug probe` where it happens and
[open an issue](https://github.com/Narcissus-tazetta/XaeroNav/issues/new/choose) with that output —
it shows the current state and what the search reached and why it stopped, which is usually enough
to reproduce the problem here.

## Building

```bash
./gradlew build collectJars
```

This builds every target (Minecraft version × loader) at once, and also runs `spotlessCheck`
(unused imports, trailing whitespace, final newline) and both test suites. `collectJars` gathers
each target's jar into `build/libs/`.

How the targets are set up, and how to add one, is in [docs/multiloader.md](docs/multiloader.md).
Release publishing and its required repository settings are documented in [docs/releasing.md](docs/releasing.md).

The suite is split by cost. `./gradlew test` runs everything except the searches over real saved
world data, which take a few minutes run in parallel (about 4 on a 10-core machine); those carry `@Tag("slow")` and run as `./gradlew slowTest`.
`build` runs both, so CI covers the whole suite.

```bash
./gradlew test       # fast, a few seconds
./gradlew slowTest   # real-terrain pathfinding searches
```

The pathfinding core does not depend on the loader or the Minecraft version, so the tests only
actually run on the canonical node (`canonical_test_node` in `stonecutter.properties.toml`).

Running a dev client (pick a target). The script switches the active target first, then starts the
client; anything after the target name is passed on to Gradle. IntelliJ IDEA gets the same thing
as run configurations in `.run/`.

```bash
tools/run-client.sh 1.21.1-neoforge                      # with Xaero
tools/run-client.sh 1.20.1-forge                         # any other target
tools/run-client.sh 1.21.1-neoforge -Pwith_xaero=false   # without Xaero (to check fallback behavior)
```

Xaero is only on the classpath for compiling and for the dev client; it isn't bundled with the
release.

Some jars also run on older Minecraft versions than the one they're built for (for example the
1.21.10 Fabric jar on 1.21.9). `tools/compat_check.py` builds the release jars and creates a Prism
Launcher instance for each of those versions, with the matching Xaero and Fabric API. With `--auto`
it launches them one by one and reports whether every Xaero hook ran.

```bash
tools/compat_check.py                    # create the instances, then play them by hand
tools/compat_check.py --auto             # launch each one and check the Xaero hooks
tools/compat_check.py --auto 1.21.9-fabric
```

### Layout

```
pathfinding/
  astar/    A* core, heap, heuristics, safety checks
  coarse/   Coarse terrain from Xaero's map / live sampling, and long-distance waypoint chains
  flight/   3D aerial pathfinding while gliding (coarse route, grid A*, smoothing)
  world/    Block reads (CellSource / ChunkView / CellData) and search bounds
  cost/     Movement and digging cost baselines
  async/    Worker-thread execution and cancellation
client/     Route state, rendering, HUD, guidance, commands, keybinds
mixin/xaero/  Hooks into Xaero's World Map / Minimap (required=false)
config/     TOML configuration (defined once, only the backing store differs per loader)
platform/   Per-loader startup and event wiring. No loader-specific code lives anywhere else
```

The search core never looks at the Minecraft world directly. It reads blocks through
[`CellSource`](src/main/java/net/prason/xaeronav/pathfinding/world/CellSource.java), a 4-method
window. The production implementation is `ChunkView`; tests pass `FakeCells`, which lets terrain be
written as text.

## License

MIT ([LICENSE](LICENSE)).

Movement cost baselines are informed by measurements used in
[Baritone](https://github.com/cabaletta/baritone) (LGPL), but the code itself is an independent
implementation.
