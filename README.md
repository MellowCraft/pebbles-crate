# Pebble's Crates

Loot crates for Fabric servers, laid out the way [PhoenixCrates](https://www.phoenixplugins.com/product/phoenix-crates)
lays its own out: one file per crate, one per key, one per opening animation, an in-game editor that
writes those files as you click, holograms, GUI opening animations, and any number of players opening
the same crate at once.

Server-side. Players do not need the mod installed.

| | |
|---|---|
| Minecraft | 1.21.1 |
| Loader | Fabric, loader 0.16.5 or newer |
| Java | 21 |
| Required | [Fabric API](https://modrinth.com/mod/fabric-api), [Fabric Language Kotlin](https://modrinth.com/mod/fabric-language-kotlin) |
| Optional | [LuckPerms](https://luckperms.net/) for permission nodes instead of op level; MongoDB for cross-server key wallets |

## Quickstart

1. `/crates editor` → **Crates** → **Create a crate**, and type an id in chat (`vote`). A key with the
   same id is created with it.
2. Open **Rewards** and click items in your own inventory. Each becomes a reward that gives exactly
   that item.
3. **Get the Placer**, then right-click any block with the paper. That block is now the crate.
4. `/crates giveKey vote <player> 1`
5. Right-click the crate to open it, left-click to preview it.

Nothing needs a reload: every click in the editor is written to the crate's file immediately.

## Files

```
config/pebbles-crate/
  crates/<id>.json        one crate each
  keys/<id>.json          one key each
  animations/<id>.json    one opening animation each
  rarities.json           the rarity tiers rewards can belong to
  locations.json          every placed crate
  config.json             server-wide settings
  messages.json           every line said to players
  editor.json             the editor's own text, for translating it
  playerdata/keys.json    virtual key wallets (local storage)
  playerdata/progress.json   openings counted, limits used, keys and rewards waiting for a player
  playerdata/in-flight.json  openings running right now (see Crash safety)
  logs/openings-<month>.log  one line per opening
  backups/                originals moved here by a migration
```

The editor and the files are the same thing seen two ways. Edit a file by hand and run
`/crates reload`; edit in game and the file changes under you.

### A crate

```json
{
  "enabled": true,
  "identifier": "vote",
  "display-name": "&e&lVote Crate",
  "open-cooldown": 0,
  "simultaneous-openings": true,
  "permission": { "required": false, "permission": "pebbles.crate.vote" },
  "idle-effects": { "style": "cross-spiral", "particle": "minecraft:firework" },
  "opening-animation": {
    "pre-open": "DEFAULT",
    "open": "CSGO_GUI",
    "display": "DEFAULT",
    "display-ticks": 60,
    "display-scale": 1.25
  },
  "hologram": {
    "enabled": true,
    "offset": 0.0,
    "line-gap": 0.3,
    "scale": 1.0,
    "billboard": "CENTER",
    "see-through": false,
    "text-shadow": false,
    "text-opacity": 255,
    "background": "#40000000",
    "lines": ["&e&l%name%", "", "&aRight &7Click to open", "&cLeft &7Click to preview"]
  },
  "key-required": true,
  "keys-per-opening": 1,
  "linked-keys-ids": ["vote"],
  "allow-open-command": true,
  "broadcast": { "message": "&6%player% &fwon %reward% &ffrom %crate%" },
  "clicks": { "open": "RIGHT", "preview": "LEFT" },
  "preview-item": false,
  "rewards-mode": "RANDOM",
  "open-cost": { "engine": "NONE", "amount": 0.0, "currency": "", "key-skips-cost": false },
  "mass-opening": { "enabled": true, "max-amount": 64 },
  "rewards": {
    "0": {
      "enabled": true,
      "identifier": "reward_1783907600221",
      "display-item": { "material": "minecraft:diamond_sword", "amount": 1, "nbt": "{\"minecraft:custom_name\":'\"Blade\"'}" },
      "win-commands": ["give %player% minecraft:diamond_sword[minecraft:custom_name='\"Blade\"'] 1"],
      "weight": 40.0,
      "broadcast": false,
      "allow-win-message": true,
      "required-permissions": [],
      "win-limits": -1,
      "global-win-limit": -1,
      "guaranteed-win": -1,
      "required-keys": 1,
      "rarity": "rare"
    }
  }
}
```

| Field | Meaning |
|---|---|
| `identifier` | The crate's id: lower case, digits, `_`, `-`. Used by commands, keys and `locations.json`. |
| `open-cooldown` | Seconds a player waits between two openings of this crate. |
| `simultaneous-openings` | On: everyone can open at once and each player sees only their own animation. Off: one opener at a time, and players nearby watch. |
| `idle-effects.style` | `cross-spiral`, `spiral`, `sparkle`, `heart`, `double-helix`, `orbit`, `column`, `enchant`, `rain`, `none`. `particle` overrides the style's own. |
| `opening-animation` | Three phases, see [Opening animations](#opening-animations). |
| `key-required`, `keys-per-opening`, `linked-keys-ids` | Any linked key opens the crate; the count is taken across all of them. |
| `allow-open-command` | Whether `/crates open <id>` works for it. |
| `clicks` | `LEFT`, `RIGHT`, `BOTH` or `NONE` for each of `open` and `preview`. |
| `preview-item` | A reward cycling above the block while the crate is idle. Lifts the hologram to make room. |
| `rewards-mode` | `RANDOM` rolls; `SELECTIVE` lets the player pick, see [Selective crates](#selective-crates). |
| `open-cost` | A price besides the key, see [Open costs](#open-costs). |
| `mass-opening` | Whether, and how many, can be opened in one go, see [Mass opening](#mass-opening). |
| `rewards.*.display-item` | Only ever shown. `nbt` is component SNBT (pre-1.20.5 tag compounds are still read). |
| `rewards.*.win-commands` | Run as console, standing at the player, when the reward is won. This is what the player actually receives. |
| `rewards.*.weight` | Relative weight. The chance shown is weight ÷ sum of all enabled weights. |
| `rewards.*.broadcast` | Announce the win with the crate's `broadcast.message`, or the reward's own `broadcast-message`. |
| `rewards.*.allow-win-message` | Tell the winner, with `reward.won` from `messages.json` or the reward's own `win-message`. |
| `rewards.*.required-permissions` | A player missing any of these can never roll the reward. |
| `rewards.*.win-limits` | How often one player may win it. `-1` is no limit. |
| `rewards.*.global-win-limit` | How often it may be won by the whole server. `-1` is no limit. |
| `rewards.*.guaranteed-win` | A player who has gone this many openings without it wins it on the next. `-1` is off. |
| `rewards.*.required-keys` | Its price in a `SELECTIVE` crate. |
| `rewards.*.rarity` | An id from `rarities.json`, see [Rarities](#rarities). |

**Items added in game become give commands.** Clicking an item in the Rewards screen writes a reward
whose `display-item` is that item and whose `win-commands` holds the `give` line that reproduces it,
components and all. The file never contains anything you cannot read and change.

### A key

```json
{
  "enabled": true,
  "identifier": "vote",
  "display-name": "&eVote Key",
  "item": { "material": "minecraft:tripwire_hook", "amount": 1, "lore": ["&7Opens a Vote Crate"] },
  "glowing": false,
  "virtual": false
}
```

A physical key is the item with the key's id in its custom data; an item that merely looks the same
is not a key. A `virtual` key is a balance in the player's wallet (`/keys`). Switching a key to
virtual strands the items already handed out — `/crates convertKeys <players>` turns them into
balance.

### Opening animations

An opening has three phases, chosen per crate:

| Phase | Values |
|---|---|
| `pre-open` — an effect at the block | `NONE`, `DEFAULT`, `CRACK`, `LIGHTNING`, `FIRE`, `BLASTING`, `SONIC_BOOM` |
| `open` — the roll | The id of a file in `animations/` |
| `display` — the prize above the block | `NONE`, `DEFAULT`, `HELIX`, `FIRE_SPIRAL`, `SMOKE_SPIRAL`, `FIREWORK` |

The `open` phase is a file. Its name, upper-cased, is its id: `animations/vertical.json` is
`VERTICAL`. These ship by default:

| Id | Type | What it does |
|---|---|---|
| `CSGO_GUI` | `CSGO_GUI` | Rewards scroll along a row and slow to a stop on yours |
| `COLORED_CSGO_GUI` | `CSGO_GUI` | The same with the background changing colour each step |
| `RING_CAROUSEL_GUI` | `CSGO_GUI` | The same track bent into a ring |
| `FLASH_CYCLE_GUI` | `CSGO_GUI` | A one-slot track: a single slot flashing through rewards |
| `SPOTLIGHT_GUI` | `SPOTLIGHT_GUI` | A highlight sweeps a row of rewards and stops on yours |
| `FLIP_CARDS_GUI` | `FLIP_CARDS_GUI` | Cards turn over and vanish until yours is left |
| `SNAKE_GUI` | `SNAKE_GUI` | Two trails run in from the ends of the track and meet on yours |
| `BLACKOUT_GUI` | `BLACKOUT_GUI` | Every slot flashes rewards, then the screen goes dark in rings around yours |
| `RAINBOW_GUI` | `RAINBOW_GUI` | A storm of colour that settles, column by column, onto yours |
| `ROLL` | `ROLL` | Rewards flick past above the block (the pre-3.0 animation) |

```json
{
  "type": "CSGO_GUI",
  "name": "CSGO",
  "icon": "minecraft:chest",
  "title": "%crate%",
  "rows": 3,
  "filler": "minecraft:gray_stained_glass_pane",
  "marker": "minecraft:lime_stained_glass_pane",
  "rainbow-filler": false,
  "slots": { "track": [10, 11, 12, 13, 14, 15, 16], "winning": 13, "markers": [4, 22] },
  "timing": { "spin-steps": 40, "slow-down-steps": 12, "ticks-per-step": 2, "result-hold-ticks": 40 },
  "sounds": {
    "start": "minecraft:block.chest.open;0.6;1.0",
    "tick": "minecraft:ui.button.click;0.4;1.2",
    "win": "minecraft:entity.player.levelup;0.8;1.0"
  }
}
```

To make your own, clone one in the editor (or copy a file), keep its `type`, and change the slots.
`track` is ordered: it is the path rewards travel, so a column, a ring or a zig-zag are all just a
different list. Sounds are `id;volume;pitch`; blank is silence.

Closing a GUI animation skips to the result. GUI animations play anywhere; `ROLL`, the pre-open
effects and the reward display need a placed crate within 32 blocks, so `/crates open` away from one
simply skips them.

### Holograms

Every placed crate shows its `hologram.lines`, one text display per line, sent to each player
individually. Lines can therefore differ per viewer: `%name%`, `%player%`, `%keys%`
(`%virtual_keys%`), `%cooldown%`, `%online%`, `%max_online%`. A blank line is a gap. Edits apply to
placed crates at once.

## Rarities

`rarities.json` lists tiers, each with a `display-name` and a `weight`. A reward given a `rarity`
stops competing on its own weight: its **tier** weighs what the file says, and the reward's weight
only decides its share of that tier. Ten common rewards and one legendary are still 60-to-1 if the
tiers say so — adding an eleventh common one never makes the legendary rarer. Rewards without a
rarity keep their plain weight. `%rarity%` works in win and broadcast messages.

## Win limits and guaranteed rewards

A reward that has hit its `win-limits` (per player) or `global-win-limit` (whole server) leaves the
roll, and its chance is shared out among the rest. A `guaranteed-win` of 50 means nobody opens the
crate 50 times without getting it. The preview shows a player their own count against each limit.
`/crates resetPlayerWinLimit`, `resetGlobalWinLimit` and `resetOpenings` wipe the counts.

## Mass opening

Sneak-click a crate, or `/crates open <crate> <amount>`: that many openings at once, no animation,
and one screen at the end showing what was won. Limits and guarantees hold inside the batch. A
crate's `mass-opening.max-amount` caps a batch; `enabled: false` turns it off.

## Selective crates

With `"rewards-mode": "SELECTIVE"` there is no roll: opening the crate shows its rewards, and the
player takes the one they click for its `required-keys`. Win limits still apply.

## Open costs

`open-cost.engine` is `NONE`, `XP_LEVELS`, or `ECONOMY`. `ECONOMY` works with any economy mod that
supports Patbox's [Common Economy API](https://github.com/Patbox/common-economy-api); `currency`
names one of its currencies, or is left blank for the server's first. With `key-skips-cost` a key
opens the crate for free and the cost is what a player without one pays; otherwise both are needed.

## Offline keys and crash safety

`/crates giveKey` (and `/padmin givekey`) take any player name, online or not. Keys for someone
offline are written to `playerdata/progress.json` at once and handed over two seconds after they
next join — so a vote that lands while a player is away is no longer lost.

A key is taken when an opening starts and the reward given when its animation ends. Each opening is
therefore written to `playerdata/in-flight.json` in between. If the server dies mid-animation, the
next start finds it there and the player gets the reward when they join. Leaving mid-animation, or
a normal stop, pays out immediately.

## The opening log

Every opening is one line in `logs/openings-<year>-<month>.log`: time, player, crate, reward.
`/crates history <player> [count]` shows a player's most recent ones.

## Placeholders

With the [Text Placeholder API](https://placeholders.pb4.eu/) installed:

| Placeholder | Value |
|---|---|
| `%pebbles:keys <key>%` | Keys of that id the player holds, physical or virtual |
| `%pebbles:cooldown <crate>%` | Seconds until they may open that crate again |
| `%pebbles:totalopened%` · `%pebbles:totalopened <crate>%` | Openings, in all or of one crate |

Hologram lines also accept every other mod's placeholders.

## The in-game editor

`/crates editor`, or straight to one thing with `/crates editCrate <id>` and `/crates editKey <id>`.

- **Crates** — create, clone, delete; every field in the crate file; rewards; hologram; animations;
  linked keys; a test opening that takes no key and gives nothing.
- **Rewards** — click an inventory item to add it. Inside a reward: left-click an inventory item to
  add its give command, right-click one to make it the display item. On a Cobblemon server, **Add a
  Pokémon reward** takes `charizard shiny level=50` in chat and writes the `/pokegive` command and a
  model display item for you.
- **Rarities** — the tiers in `rarities.json`.
- **Keys** — name, lore, glow, virtual; click an inventory item to copy its look.
- **Animations** — clone, delete, timing, sounds, and a slot layout screen that is the animation's
  own grid: left-click builds the track in the order you click, right-click sets the winning slot,
  shift-click sets markers.
- **Migrations** — preview and run the conversion of old-format files.

Controls are the same everywhere: left is next or `+`, right is previous or `−`, shift is ×10, `Q`
on a number types the exact value. Text is typed in chat (the line is not sent to chat; `cancel`
aborts). Chat is capped at 256 characters — anything longer goes in the file.

The editor's own text lives in `editor.json`, English on the left of every entry and whatever you
want shown on the right. `{0}`, `{1}` stand for the values a line carries.

## Commands

`/crates`, also `/crate` and `/pcrates`. Everything except the first three needs
`pebbles.admin.crate` (LuckPerms) or operator level 2.

| Command | What it does |
|---|---|
| `/crates open <crate> [amount]` | Open a crate from anywhere, if it allows it; with an amount, a mass opening |
| `/crates preview <crate> [players]` | Show a crate's rewards (to others: admin) |
| `/crates virtualKeys` | Your key wallet. Also `/keys`, `/keys send` |
| `/crates editor` · `editCrate <crate>` · `editKey <key>` | The editor |
| `/crates createCrate <id>` · `deleteCrate <crate>` | |
| `/crates giveCrate <crate> [players]` | The paper that turns a block into the crate |
| `/crates placeCrate <crate> <x y z>` · `removeCrate <x y z>` | Place or remove without the paper |
| `/crates giveKey <key> <players> [amount]` · `giveKeyAll <key> [amount]` | Physical or virtual, as the key says. Offline players get theirs on joining |
| `/crates takeKey <key> <players> [amount]` · `checkKeys <player>` | |
| `/crates convertKeys <players>` | Key items → wallet balance, for keys now virtual |
| `/crates giveReward <crate> <reward> <players>` | Hand out one reward directly |
| `/crates testOpen <crate>` | Play the opening; no key, no reward |
| `/crates simulate <crate> [count]` | Roll it many times and compare with the configured odds |
| `/crates history <player> [count]` | That player's latest openings, from the log |
| `/crates resetOpenings <players> [crate]` | Clear opening counts (and guarantee progress) |
| `/crates resetPlayerWinLimit <crate> <reward> <players>` · `resetGlobalWinLimit <crate> <reward>` | Clear win counts |
| `/crates migrate [confirm]` | Preview, then convert, old-format files |
| `/crates reload` | Re-read every file |

Shift + left-click a placed crate as an admin to take the crate off that block. A block that is a
crate cannot be broken by anyone until then.

`/padmin givekey <players> <amount> <crate name>` and `/padmin reload` still work, so vote listeners
and shops configured against 2.x keep delivering keys. The crate name may be the old `crateName`.

## Upgrading from 2.x

Old crate files (`crateName` / `crateKey` / `prize`) **keep working as they are**: they are converted
in memory when read. Run `/crates migrate` to see what would be rewritten, and
`/crates migrate confirm` to do it. Editing an old crate in the editor migrates that one crate.

| Old | New |
|---|---|
| `crates/<anything>.json` | `crates/<id>.json` + `keys/<id>.json`, where the id is the crate name lower-cased with `_` for anything else (`Vote Crate` → `vote_crate`) |
| `prize[]` | `rewards`, commands and messages untouched; `{player_name}`-style placeholders still work |
| `style` | `idle-effects`, `opening-animation.display-scale`, and an `animations/<id>_roll.json` when it retuned the roll |
| `crate_data.json` | `locations.json`, readable coordinates instead of packed ones |
| key items and wallet balances | Still valid: a key remembers its crate's old name |

Nothing is deleted. Every replaced file is moved to `backups/legacy-<time>/`.

Migrated crates behave as before: the in-world roll, no hologram, the same sounds and messages.
Three things do not carry over, and the migration report names each case: per-block style overrides
and the per-block particle blacklist (settings are per crate now), and `rewardParticleCount`.

`config.json` is unchanged. Its `animation` and `crate.cooldownMillis` values now only seed what a
migration writes; `animation.rewardSounds`, `particles.*` and `virtualKeys.storage` still apply.

## Not here (yet)

Compared with PhoenixCrates itself: rerolls, alternative rewards, event actions, per-reward and
per-limit cooldowns, the menu layout editor, and importing from other crate plugins. Admin command
replies are English only; everything players see is in `messages.json`.

## Colours

`textType` in `config.json`: `LEGACY` (`&6`, `&l`, `&#FFBF00`, bare `#FFBF00`) or `MINIMESSAGE`
(`<gold>`, `<gradient:...>`; `&` codes keep working alongside).

## Building

```
./gradlew build
```

Needs JDK 21. The jar lands in `build/libs/`; the build also runs the tests in `src/test`.

## Supporters

Thanks to these kind folks from the Cobblemon Server discord for commissioning this free mod:

**Fiddy**: Souls Network · **Cube**: PokeCubed · **Ghoul/Rain**: Poke Meadows ·
**Ojcastillo29**: Treasure Network · **Frosteffects**: Lunar Legends
