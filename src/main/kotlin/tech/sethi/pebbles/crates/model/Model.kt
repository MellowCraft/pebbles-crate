package tech.sethi.pebbles.crates.model

import net.minecraft.component.ComponentChanges
import net.minecraft.component.DataComponentTypes
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.nbt.NbtCompound
import net.minecraft.registry.Registries
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import tech.sethi.pebbles.crates.PebblesCrate
import tech.sethi.pebbles.crates.util.NbtItemUtil
import tech.sethi.pebbles.crates.util.setLore
import tech.sethi.pebbles.crates.util.styledText

/*
 * The on-disk shapes. Field names are written kebab-case by the store's Gson (displayName ->
 * "display-name"), which is what keeps the files looking like PhoenixCrates' own. Everything is a
 * `var` with a default: the editor mutates these objects in place and writes them straight back,
 * and a file that leaves a field out simply reads back as the default.
 */

class ItemSpec(
    var material: String = "minecraft:chest",
    var amount: Int = 1,
    var displayName: String? = null,
    var lore: MutableList<String>? = null,
    /** Component changes as SNBT. Pre-1.20.5 tag compounds are still accepted, see [NbtItemUtil]. */
    var nbt: String? = null,
) {
    fun toStack(): ItemStack {
        val item = Identifier.tryParse(material)?.let { Registries.ITEM.get(it) } ?: Items.AIR
        val count = amount.coerceAtLeast(1)
        if (item == Items.AIR) {
            return ItemStack(Items.BARRIER).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal("Unknown item: $material"))
            }
        }
        val stack = NbtItemUtil.applyNbt(ItemStack(item, count), nbt, count, "item '$material'")
        displayName?.let { stack.set(DataComponentTypes.CUSTOM_NAME, styledText(it)) }
        lore?.let { lines -> setLore(stack, lines.map { styledText(it) }) }
        return stack
    }

    companion object {
        /** A spec that rebuilds exactly this stack: every component it carries goes into [nbt]. */
        fun of(stack: ItemStack): ItemSpec = ItemSpec(
            material = Registries.ITEM.getId(stack.item).toString(),
            amount = stack.count,
            nbt = changesOf(stack)?.takeIf { !it.isEmpty }?.toString()
        )

        private fun changesOf(stack: ItemStack): NbtCompound? =
            ComponentChanges.CODEC.encodeStart(PebblesCrate.nbtOps, stack.componentChanges).result()
                .orElse(null) as? NbtCompound

        /**
         * The `/give` line that hands out exactly this stack. Written into the reward's
         * `win-commands`, so what a player receives is always readable (and editable) in the file.
         */
        fun giveCommand(stack: ItemStack): String {
            val changes = changesOf(stack)
            val components = changes?.keys.orEmpty().joinToString(",") { key ->
                // "!id" is how a removed default component is encoded, and how /give spells it too
                if (key.startsWith("!")) key else "$key=${changes?.get(key)}"
            }
            val suffix = if (components.isEmpty()) "" else "[$components]"
            return "give %player% ${Registries.ITEM.getId(stack.item)}$suffix ${stack.count}"
        }
    }
}

class Reward(
    var enabled: Boolean = true,
    var identifier: String = "reward_${System.currentTimeMillis()}",
    /** Only ever shown. What the player receives is whatever [winCommands] do. */
    var displayItem: ItemSpec = ItemSpec("minecraft:paper"),
    var winCommands: MutableList<String> = mutableListOf(),
    var weight: Double = 100.0,
    var broadcast: Boolean = false,
    /** Overrides the crate's `broadcast.message` for this one reward. */
    var broadcastMessage: String? = null,
    var allowWinMessage: Boolean = true,
    /** Overrides `reward.won` in messages.json for this one reward. */
    var winMessage: String? = null,
    var requiredPermissions: MutableList<String> = mutableListOf(),
    /** How often one player may win this; -1 is no limit. */
    var winLimits: Int = -1,
    /** How often it may be won by everyone together; -1 is no limit. */
    var globalWinLimit: Int = -1,
    /** A player who has gone this many openings without it wins it on the next; -1 is off. */
    var guaranteedWin: Int = -1,
    /** What it costs to pick in a SELECTIVE crate. Ignored when the crate rolls. */
    var requiredKeys: Int = 1,
    /** An id from rarities.json. Its weight is then the tier's, shared out by [weight] within it. */
    var rarity: String? = null,
) {
    fun icon(): ItemStack = displayItem.toStack()

    /** The name as config text where there is one, so its colour codes survive into messages. */
    fun name(): String = displayItem.displayName ?: icon().name.string
}

class Permission(var required: Boolean = false, var permission: String = "")

class IdleEffects(
    /** One of [tech.sethi.pebbles.crates.config.ParticleStyle]'s ids; `none` draws nothing. */
    var style: String = "cross-spiral",
    /** Null uses the style's own default particle. */
    var particle: String? = null,
)

class OpeningAnimation(
    var preOpen: String = "DEFAULT",
    /** An animation id: the upper-cased name of a file in `animations/`. */
    var open: String = "CSGO_GUI",
    var display: String = "DEFAULT",
    var displayTicks: Int = 60,
    var displayScale: Double = 1.25,
    /** Replaces the particle the chosen reward display throws. */
    var displayParticle: String? = null,
)

class Hologram(
    var enabled: Boolean = true,
    var offset: Double = 0.0,
    var lineGap: Double = 0.3,
    var scale: Double = 1.0,
    var billboard: String = "CENTER",
    var seeThrough: Boolean = false,
    var textShadow: Boolean = false,
    var textOpacity: Int = 255,
    /** `#AARRGGBB`, `#RRGGBB` or `A,R,G,B`. */
    var background: String = "#40000000",
    var lines: MutableList<String> = mutableListOf(
        "&e&l%name%", "", "&aRight &7Click to open", "&cLeft &7Click to preview"
    ),
)

class Broadcast(var message: String = "&6%player% &fwon %reward% &ffrom %crate%")

/** Each is LEFT, RIGHT, BOTH or NONE. */
class Clicks(var open: String = "RIGHT", var preview: String = "LEFT") {
    fun opens(right: Boolean) = matches(open, right)
    fun previews(right: Boolean) = matches(preview, right)
    private fun matches(setting: String, right: Boolean) = when (setting.uppercase()) {
        "BOTH" -> true
        "RIGHT" -> right
        "LEFT" -> !right
        else -> false
    }
}

/** `engine` is NONE, XP_LEVELS, or ECONOMY (through the Common Economy API, when a mod provides it). */
class OpenCost(
    var engine: String = "NONE",
    var amount: Double = 0.0,
    /** An economy currency id such as `mymod:coins`; blank uses the server's first currency. */
    var currency: String = "",
    /** On: a player holding a key pays the key and no cost; without one they pay the cost instead. */
    var keySkipsCost: Boolean = false,
) {
    val active: Boolean get() = !engine.equals("NONE", ignoreCase = true) && amount > 0
}

class MassOpening(var enabled: Boolean = true, var maxAmount: Int = 64)

class Rarity(var identifier: String = "", var displayName: String = "", var weight: Double = 1.0)

class Crate(
    var enabled: Boolean = true,
    var identifier: String = "",
    var displayName: String = "",
    /** Seconds a player waits between two openings of this crate. */
    var openCooldown: Int = 0,
    /** On: any number of players open at once and each sees only their own animation. */
    var simultaneousOpenings: Boolean = true,
    var permission: Permission = Permission(),
    var idleEffects: IdleEffects = IdleEffects(),
    var openingAnimation: OpeningAnimation = OpeningAnimation(),
    var hologram: Hologram = Hologram(),
    var keyRequired: Boolean = true,
    var keysPerOpening: Int = 1,
    var linkedKeysIds: MutableList<String> = mutableListOf(),
    var allowOpenCommand: Boolean = true,
    var broadcast: Broadcast = Broadcast(),
    var clicks: Clicks = Clicks(),
    /** A reward cycling above the block while the crate is idle; lifts the hologram to make room. */
    var previewItem: Boolean = false,
    /** RANDOM rolls a reward by weight; SELECTIVE lets the player pick one and pay its `required-keys`. */
    var rewardsMode: String = "RANDOM",
    var openCost: OpenCost = OpenCost(),
    var massOpening: MassOpening = MassOpening(),
    var rewards: LinkedHashMap<String, Reward> = linkedMapOf(),
    /** The `crateName` this crate had before migration, so old placer papers still resolve. */
    var legacyNames: MutableList<String>? = null,
) {
    val selective: Boolean get() = rewardsMode.equals("SELECTIVE", ignoreCase = true)

    fun addReward(reward: Reward) {
        // The default id is a timestamp; two rewards added in the same millisecond must still differ
        while (rewards.values.any { it.identifier == reward.identifier }) reward.identifier += "_"
        var index = rewards.size
        while (rewards.containsKey("$index")) index++
        rewards["$index"] = reward
    }
}

class Key(
    var enabled: Boolean = true,
    var identifier: String = "",
    var displayName: String = "",
    var item: ItemSpec = ItemSpec("minecraft:tripwire_hook"),
    var glowing: Boolean = false,
    /** Held in the player's wallet instead of their inventory. */
    var virtual: Boolean = false,
    /** Old `crateName`s whose key items and wallet balances this key honours. */
    var legacyNames: MutableList<String>? = null,
)

class AnimSlots(
    /** The slots the animation runs through, in order: the CSGO track, the spotlight row, the cards. */
    var track: MutableList<Int> = mutableListOf(10, 11, 12, 13, 14, 15, 16),
    /** Where the prize comes to rest on a CSGO track. */
    var winning: Int = 13,
    var markers: MutableList<Int> = mutableListOf(4, 22),
)

class AnimTiming(
    var spinSteps: Int = 40,
    /** How many of the last steps each take one tick longer than the one before. */
    var slowDownSteps: Int = 12,
    var ticksPerStep: Int = 2,
    var resultHoldTicks: Int = 40,
)

/** Each is `sound_id;volume;pitch`, or blank for silence. */
class AnimSounds(
    var start: String = "minecraft:block.chest.open;0.6;1.0",
    var tick: String = "minecraft:ui.button.click;0.4;1.2",
    var win: String = "minecraft:entity.player.levelup;0.8;1.0",
)

class AnimationFile(
    /**
     * The engine that plays it: CSGO_GUI, SPOTLIGHT_GUI, FLIP_CARDS_GUI, SNAKE_GUI, BLACKOUT_GUI,
     * RAINBOW_GUI, or ROLL (in the world).
     */
    var type: String = "CSGO_GUI",
    var name: String = "",
    var description: String = "",
    var icon: String = "minecraft:chest",
    var title: String = "%crate%",
    var rows: Int = 3,
    var filler: String = "minecraft:gray_stained_glass_pane",
    var marker: String = "minecraft:lime_stained_glass_pane",
    var rainbowFiller: Boolean = false,
    var slots: AnimSlots = AnimSlots(),
    var timing: AnimTiming = AnimTiming(),
    var sounds: AnimSounds = AnimSounds(),
)

/** One placed crate, as written to locations.json. */
class Location(var crate: String = "", var world: String = "", var x: Int = 0, var y: Int = 0, var z: Int = 0)

/** Both the PhoenixCrates `%name%` spelling and this mod's older `{name}` one, everywhere. */
fun fillPlaceholders(
    text: String, player: String? = null, reward: String? = null, crate: String? = null, rarity: String? = null
): String {
    var out = text
    if (rarity != null) out = out.replace("%rarity%", rarity).replace("{rarity}", rarity)
    if (player != null) out = out.replace("%player%", player).replace("{player_name}", player)
    if (reward != null) out = out.replace("%reward%", reward).replace("{prize_name}", reward)
    if (crate != null) out = out.replace("%crate%", crate).replace("{crate_name}", crate)
    return out
}
