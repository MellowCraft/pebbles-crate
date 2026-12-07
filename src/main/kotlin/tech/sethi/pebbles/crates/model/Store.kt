package tech.sethi.pebbles.crates.model

import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.util.math.BlockPos
import org.slf4j.LoggerFactory
import tech.sethi.pebbles.crates.config.GlobalConfigManager
import tech.sethi.pebbles.crates.display.Holograms
import tech.sethi.pebbles.crates.util.WorldBlockPos
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Owner of everything under `config/pebbles-crate/` that describes crates:
 *
 * ```
 * crates/<id>.json       one crate each
 * keys/<id>.json         one key each
 * animations/<id>.json   one opening animation each; the file name, upper-cased, is its id
 * locations.json         every placed crate
 * ```
 *
 * Read into memory on start and on reload; every edit made in game is written straight back to the
 * one file it belongs to. Files in the pre-3.0 format (`crateName` / `crateKey` / `prize`) are
 * converted in memory as they are read, so they keep working untouched, and are rewritten in the
 * new layout by [migrate] - or the moment one of them is edited.
 */
object Store {
    private val logger = LoggerFactory.getLogger("pebbles-crates")

    val gson: Gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_DASHES).setPrettyPrinting()
        .disableHtmlEscaping().create()
    private val legacyGson = Gson()

    private val root = File("config/pebbles-crate")
    private val cratesDir = File(root, "crates")
    private val keysDir = File(root, "keys")
    private val animationsDir = File(root, "animations")
    private val locationsFile = File(root, "locations.json")
    private val raritiesFile = File(root, "rarities.json")
    private val legacyDataFile = File(root, "crate_data.json")
    private val legacyBlacklistFile = File(root, "blacklist.txt")

    /** One folder per server run, so a migration's originals all land together. */
    private val backupDir by lazy {
        File(root, "backups/legacy-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")))
    }

    val crates = LinkedHashMap<String, Crate>()
    val keys = LinkedHashMap<String, Key>()
    val animations = LinkedHashMap<String, AnimationFile>()
    val locations = LinkedHashMap<WorldBlockPos, String>()
    val rarities = LinkedHashMap<String, Rarity>()

    /** Crates that were read from an old-format file and have not been rewritten yet. */
    val legacy = LinkedHashMap<String, File>()

    /** What a migration cannot carry over, collected while reading and shown in its report. */
    private val notes = ArrayList<String>()

    /** Placed crates per world, so the particle and hologram ticks never filter the whole map. */
    @Volatile
    var byWorld: Map<String, List<WorldBlockPos>> = emptyMap()
        private set

    val pendingMigration: Boolean
        get() = legacy.isNotEmpty() || legacyDataFile.exists()

    fun slug(text: String): String =
        text.lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').ifEmpty { "crate" }

    fun reload() {
        listOf(cratesDir, keysDir, animationsDir).forEach { it.mkdirs() }
        crates.clear(); keys.clear(); animations.clear(); locations.clear(); legacy.clear(); notes.clear()

        loadAnimations()
        loadRarities()
        for (file in jsonFiles(keysDir)) {
            val key = read(file, Key::class.java) ?: continue
            if (key.identifier.isBlank()) key.identifier = slug(file.nameWithoutExtension)
            keys[key.identifier] = key
        }
        loadCrates()
        loadLocations()
        Holograms.rebuild()

        if (pendingMigration) {
            logger.warn(
                "[Pebbles-Crates] ${legacy.size} crate file(s) are still in the old format. They work as they are; " + "run '/crates migrate' to see what would change and '/crates migrate confirm' to rewrite them."
            )
        }
    }

    // ---- reading -------------------------------------------------------------------------------

    private fun jsonFiles(dir: File): List<File> =
        dir.listFiles { _, name -> name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()

    private fun <T> read(file: File, type: Class<T>): T? = try {
        gson.fromJson(file.readText(), type)
    } catch (e: Exception) {
        logger.warn("[Pebbles-Crates] ${file.path} is not readable, skipping it: ${e.message}")
        null
    }

    private fun write(file: File, value: Any) {
        try {
            file.parentFile?.mkdirs()
            file.writeText(gson.toJson(value))
        } catch (e: Exception) {
            logger.error("[Pebbles-Crates] Could not write ${file.path}", e)
        }
    }

    /**
     * The built-in animations always exist in memory, so a crate naming one never comes up empty;
     * a file of the same name replaces it. They are only written out when the folder is empty, so
     * deleting one from disk does not have it reappear on the next reload.
     */
    private fun loadAnimations() {
        val files = jsonFiles(animationsDir)
        animations.putAll(defaultAnimations())
        if (files.isEmpty()) animations.forEach { (id, animation) -> write(animationFile(id), animation) }

        for (file in files) {
            val animation = read(file, AnimationFile::class.java) ?: continue
            animations[file.nameWithoutExtension.uppercase()] = animation
        }
    }

    private fun loadRarities() {
        rarities.clear()
        if (!raritiesFile.exists()) {
            write(
                raritiesFile, listOf(
                    Rarity("common", "&7Common", 60.0),
                    Rarity("uncommon", "&aUncommon", 25.0),
                    Rarity("rare", "&9Rare", 10.0),
                    Rarity("epic", "&5Epic", 4.0),
                    Rarity("legendary", "&6Legendary", 1.0),
                )
            )
        }
        read(raritiesFile, Array<Rarity>::class.java)?.forEach { if (it.identifier.isNotBlank()) rarities[it.identifier] = it }
    }

    fun saveRarities() = write(raritiesFile, rarities.values.toList())

    private fun defaultAnimations(): LinkedHashMap<String, AnimationFile> {
        val roll = GlobalConfigManager.animation
        return linkedMapOf(
            "CSGO_GUI" to AnimationFile(
                name = "CSGO", description = "Rewards scroll past and slow to a stop on yours."
            ),
            "COLORED_CSGO_GUI" to AnimationFile(
                name = "Colored CSGO",
                description = "The CSGO track with the background changing colour on every step.",
                icon = "minecraft:magenta_glazed_terracotta",
                rainbowFiller = true
            ),
            "RING_CAROUSEL_GUI" to AnimationFile(
                name = "Ring Carousel",
                description = "Rewards circle a ring and stop with yours at the top.",
                icon = "minecraft:clock",
                rows = 5,
                slots = AnimSlots(mutableListOf(13, 14, 15, 24, 33, 32, 31, 30, 29, 20, 11, 12), 13, mutableListOf(4, 22)),
                timing = AnimTiming(spinSteps = 48)
            ),
            "FLASH_CYCLE_GUI" to AnimationFile(
                name = "Flash Cycle",
                description = "One slot flashes through the rewards and settles on yours.",
                icon = "minecraft:glowstone_dust",
                slots = AnimSlots(mutableListOf(13), 13, mutableListOf(4, 12, 14, 22)),
                timing = AnimTiming(spinSteps = 30, slowDownSteps = 10)
            ),
            "SPOTLIGHT_GUI" to AnimationFile(
                type = "SPOTLIGHT_GUI",
                name = "Spotlight",
                description = "A highlight sweeps a row of rewards and stops on yours.",
                icon = "minecraft:spyglass",
                slots = AnimSlots(markers = mutableListOf()),
                timing = AnimTiming(spinSteps = 21, slowDownSteps = 8)
            ),
            "FLIP_CARDS_GUI" to AnimationFile(
                type = "FLIP_CARDS_GUI",
                name = "Flip Cards",
                description = "Cards turn over and vanish one by one until yours is left.",
                icon = "minecraft:paper",
                marker = "minecraft:black_stained_glass_pane",
                slots = AnimSlots(markers = mutableListOf()),
                timing = AnimTiming(ticksPerStep = 4)
            ),
            "SNAKE_GUI" to AnimationFile(
                type = "SNAKE_GUI",
                name = "Snake",
                description = "Two trails run in from the ends of the track and meet on your reward.",
                icon = "minecraft:lead",
                slots = AnimSlots(mutableListOf(9, 10, 11, 12, 13, 14, 15, 16, 17), 13, mutableListOf()),
                timing = AnimTiming(ticksPerStep = 5)
            ),
            "BLACKOUT_GUI" to AnimationFile(
                type = "BLACKOUT_GUI",
                name = "Blackout",
                description = "Every slot flashes rewards, then the screen goes dark ring by ring around yours.",
                icon = "minecraft:black_concrete",
                rows = 5,
                filler = "minecraft:black_stained_glass_pane",
                slots = AnimSlots(mutableListOf(), 22, mutableListOf()),
                timing = AnimTiming(spinSteps = 20, ticksPerStep = 3)
            ),
            "RAINBOW_GUI" to AnimationFile(
                type = "RAINBOW_GUI",
                name = "Rainbow",
                description = "A storm of colour that settles, column by column, onto your reward.",
                icon = "minecraft:prismarine_shard",
                rows = 5,
                filler = "minecraft:white_stained_glass_pane",
                slots = AnimSlots(mutableListOf(), 22, mutableListOf()),
                timing = AnimTiming(spinSteps = 24, ticksPerStep = 2)
            ),
            // The animation this mod has always played, with whatever config.json had it tuned to.
            "ROLL" to AnimationFile(
                type = "ROLL",
                name = "Roll",
                description = "Rewards flick past above the crate block. Needs a placed crate.",
                icon = "minecraft:item_frame",
                timing = AnimTiming(spinSteps = roll.steps, slowDownSteps = 0, ticksPerStep = roll.ticksPerStep.toInt()),
                sounds = AnimSounds(start = "", tick = soundSpec(roll.shuffleSound.id, roll.shuffleSound.volume, roll.shuffleSound.pitch), win = "")
            ),
        )
    }

    private fun soundSpec(id: String, volume: Float, pitch: Float) = "$id;$volume;$pitch"

    private fun loadCrates() {
        val oldFormat = ArrayList<Pair<File, JsonObject>>()

        for (file in jsonFiles(cratesDir)) {
            val json = try {
                JsonParser.parseString(file.readText()) as? JsonObject
            } catch (e: Exception) {
                logger.warn("[Pebbles-Crates] ${file.name} is not valid JSON, skipping it: ${e.message}")
                null
            } ?: continue

            if (json.has("crateName")) {
                oldFormat += file to json
                continue
            }

            val crate = try {
                gson.fromJson(json, Crate::class.java)
            } catch (e: Exception) {
                logger.warn("[Pebbles-Crates] ${file.name} is not a readable crate, skipping it: ${e.message}")
                null
            } ?: continue
            if (crate.identifier.isBlank()) crate.identifier = slug(file.nameWithoutExtension)
            crates[crate.identifier] = crate
        }

        // After the new-format files, so an id they already use is never taken by a conversion.
        oldFormat.forEach { (file, json) -> convertLegacy(file, json) }
    }

    private fun loadLocations() {
        if (locationsFile.exists()) {
            read(locationsFile, Array<Location>::class.java)?.forEach {
                locations[WorldBlockPos(it.world, BlockPos(it.x, it.y, it.z))] = it.crate
            }
        } else if (legacyDataFile.exists()) {
            loadLegacyLocations()
        }
        reindex()
    }

    private fun reindex() {
        byWorld = locations.keys.groupBy { it.worldId }
    }

    // ---- the old format ------------------------------------------------------------------------

    private class LegacySound(val id: String? = null, val volume: Float? = null, val pitch: Float? = null)
    private class LegacyStyle(
        val particleStyle: String? = null,
        val particleType: String? = null,
        val shuffleSound: LegacySound? = null,
        val rewardSound: LegacySound? = null,
        val rewardParticle: String? = null,
        val rewardParticleCount: Int? = null,
        val animationSteps: Int? = null,
        val ticksPerStep: Int? = null,
        val finalScale: Double? = null,
    )

    private class LegacyKey(
        val material: String? = null, val name: String? = null, val nbt: String? = null, val lore: List<String>? = null
    )

    private class LegacyPrize(
        val name: String? = null,
        val material: String? = null,
        val amount: Int = 1,
        val nbt: String? = null,
        val commands: List<String>? = null,
        val broadcast: String? = null,
        val messageToOpener: String? = null,
        val lore: List<String>? = null,
        val chance: Double = 0.0,
    )

    private class LegacyCrate(
        val crateName: String? = null,
        val crateKey: LegacyKey? = null,
        val screenName: String? = null,
        val virtualKey: Boolean? = null,
        val style: LegacyStyle? = null,
        val prize: List<LegacyPrize?>? = null,
    )

    /**
     * One old crate file becomes a crate, the key that opens it, and - only when its style retuned
     * the roll - an animation of its own. Everything is chosen to behave as the old file did: the
     * in-world roll, no hologram, the same sounds, the same messages.
     */
    private fun convertLegacy(file: File, json: JsonObject) {
        val old = try {
            legacyGson.fromJson(json, LegacyCrate::class.java)
        } catch (e: Exception) {
            logger.warn("[Pebbles-Crates] ${file.name} is not a readable old-format crate, skipping it: ${e.message}")
            return
        }
        val name = old.crateName?.takeIf { it.isNotBlank() } ?: return

        if (crates.values.any { it.legacyNames?.contains(name) == true }) {
            logger.warn("[Pebbles-Crates] '$name' has already been migrated; the old file ${file.name} is ignored")
            return
        }

        val base = slug(name)
        var id = base
        var suffix = 2
        while (crates.containsKey(id)) id = "${base}_${suffix++}"

        val global = GlobalConfigManager.config
        val style = old.style

        val crate = Crate(
            identifier = id,
            displayName = old.screenName ?: name,
            openCooldown = (global.crate.cooldownMillis / 1000).toInt(),
            idleEffects = IdleEffects(style?.particleStyle ?: "cross-spiral", style?.particleType),
            openingAnimation = OpeningAnimation(
                preOpen = "NONE",
                open = "ROLL",
                display = "DEFAULT",
                displayTicks = global.animation.holdTicks.toInt(),
                displayScale = style?.finalScale ?: global.animation.finalScale.toDouble(),
                displayParticle = style?.rewardParticle
            ),
            hologram = Hologram(enabled = false),
            linkedKeysIds = mutableListOf(id),
            legacyNames = mutableListOf(name),
        )

        for (prize in old.prize.orEmpty()) {
            if (prize?.name == null || prize.material == null) continue
            crate.addReward(
                Reward(
                    identifier = "reward_${crate.rewards.size}",
                    displayItem = ItemSpec(prize.material, prize.amount, prize.name, prize.lore?.toMutableList(), prize.nbt),
                    winCommands = prize.commands.orEmpty().toMutableList(),
                    weight = prize.chance,
                    broadcast = !prize.broadcast.isNullOrEmpty(),
                    broadcastMessage = prize.broadcast?.takeIf { it.isNotEmpty() },
                    allowWinMessage = !prize.messageToOpener.isNullOrEmpty(),
                    winMessage = prize.messageToOpener?.takeIf { it.isNotEmpty() },
                )
            )
        }

        if (style != null && (style.shuffleSound != null || style.rewardSound != null || style.animationSteps != null || style.ticksPerStep != null)) {
            val animationId = "${id.uppercase()}_ROLL"
            if (animationId !in animations) {
                val roll = defaultAnimations().getValue("ROLL")
                style.animationSteps?.let { roll.timing.spinSteps = it }
                style.ticksPerStep?.let { roll.timing.ticksPerStep = it }
                style.shuffleSound?.let {
                    val default = global.animation.shuffleSound
                    roll.sounds.tick = soundSpec(it.id ?: default.id, it.volume ?: default.volume, it.pitch ?: default.pitch)
                }
                style.rewardSound?.let {
                    val default = global.animation.rewardSounds.firstOrNull()
                    roll.sounds.win = soundSpec(
                        it.id ?: default?.id ?: "minecraft:block.note_block.bell",
                        it.volume ?: default?.volume ?: 0.5f,
                        it.pitch ?: default?.pitch ?: 1.0f
                    )
                }
                roll.name = "$name roll"
                animations[animationId] = roll
            }
            crate.openingAnimation.open = animationId
        }
        if (style?.rewardParticleCount != null) {
            notes += "${file.name}: rewardParticleCount is not carried over; the burst uses particles.rewardCount from config.json"
        }

        if (id !in keys) {
            val key = old.crateKey
            keys[id] = Key(
                identifier = id,
                displayName = key?.name ?: name,
                item = ItemSpec(
                    key?.material ?: global.crate.defaultKeyMaterial, 1, null, key?.lore?.toMutableList(), key?.nbt
                ),
                virtual = global.virtualKeys.enabled && old.virtualKey != false,
                legacyNames = mutableListOf(name),
            )
        }

        crates[id] = crate
        legacy[id] = file
    }

    /** crate_data.json: `worldId:packedPos` (or a bare packed pos) to a crate name or `{name, style}`. */
    private fun loadLegacyLocations() {
        val rootObject = try {
            JsonParser.parseString(legacyDataFile.readText()) as? JsonObject
        } catch (e: Exception) {
            logger.warn("[Pebbles-Crates] crate_data.json is not readable, no placed crates were taken from it: ${e.message}")
            null
        } ?: return

        var styled = 0
        for ((encoded, element) in rootObject.entrySet()) {
            val pos = try {
                WorldBlockPos.decode(encoded)
            } catch (e: Exception) {
                continue
            }
            val name = when {
                element.isJsonPrimitive -> element.asString
                element is JsonObject -> element.get("name")?.takeIf { it.isJsonPrimitive }?.asString
                else -> null
            } ?: continue
            if (element is JsonObject && element.has("style")) styled++
            locations[pos] = crateByName(name)?.identifier ?: slug(name)
        }

        if (styled > 0) {
            notes += "crate_data.json: $styled placed crate(s) had a style of their own. Styles are per crate now, so those blocks follow their crate's settings."
        }
        val blacklisted = legacyBlacklistFile.takeIf { it.exists() }?.readLines()?.count { it.isNotBlank() } ?: 0
        if (blacklisted > 0) {
            notes += "blacklist.txt: $blacklisted crate block(s) had particles switched off. There is no per-block switch any more; set the crate's idle effect to 'none' instead."
        }
    }

    /**
     * What a migration would do, and - with [apply] - doing it. Nothing is deleted: every file that
     * is replaced is moved under `backups/` first.
     */
    fun migrate(apply: Boolean): List<String> {
        val report = ArrayList<String>()

        for ((id, file) in LinkedHashMap(legacy)) {
            val crate = crates[id] ?: continue
            report += "${file.name} -> crates/$id.json + keys/$id.json (${crate.rewards.size} rewards, animation ${crate.openingAnimation.open})"
            if (apply) save(crate)
        }
        if (legacyDataFile.exists()) {
            report += "crate_data.json -> locations.json (${locations.size} placed crates)"
            if (apply) {
                saveLocations()
                retire(legacyDataFile)
            }
        }
        if (apply && legacyBlacklistFile.exists()) retire(legacyBlacklistFile)

        report += notes
        if (apply) notes.clear()
        return report
    }

    private fun retire(file: File) {
        try {
            backupDir.mkdirs()
            Files.move(file.toPath(), File(backupDir, file.name).toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            logger.warn("[Pebbles-Crates] Could not move ${file.name} to ${backupDir.path}: ${e.message}")
        }
    }

    // ---- lookups and edits ---------------------------------------------------------------------

    /** By id, or by the name a crate had before it was migrated. */
    fun crateByName(name: String): Crate? =
        crates[name] ?: crates.values.firstOrNull { it.legacyNames?.contains(name) == true }

    fun crateAt(pos: WorldBlockPos): Crate? = locations[pos]?.let { crates[it] }

    fun animation(id: String): AnimationFile? = animations[id.uppercase()]

    private fun keyFile(id: String) = File(keysDir, "$id.json")
    private fun animationFile(id: String) = File(animationsDir, "${id.lowercase()}.json")

    fun save(crate: Crate) {
        crates[crate.identifier] = crate
        val file = File(cratesDir, "${crate.identifier}.json")

        // Saving an old-format crate is what migrates it: the original moves to backups first.
        legacy.remove(crate.identifier)?.let { old ->
            if (old.canonicalFile != file.canonicalFile) retire(old)
        }
        write(file, crate)

        // A crate converted in memory brought its key, and maybe an animation, along with it.
        crate.linkedKeysIds.mapNotNull { keys[it] }.filterNot { keyFile(it.identifier).exists() }.forEach { save(it) }
        val animationId = crate.openingAnimation.open.uppercase()
        animations[animationId]?.let { if (!animationFile(animationId).exists()) save(animationId, it) }

        Holograms.rebuild()
    }

    fun save(key: Key) {
        keys[key.identifier] = key
        write(keyFile(key.identifier), key)
    }

    fun save(id: String, animation: AnimationFile) {
        animations[id.uppercase()] = animation
        write(animationFile(id), animation)
    }

    /** Null when the id is taken. A key of the same id is created alongside, the way a crate expects. */
    fun createCrate(rawId: String): Crate? {
        val id = slug(rawId)
        if (id in crates) return null
        val label = id.split('_', '-').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
        if (id !in keys) save(Key(identifier = id, displayName = "&e$label Key"))
        return Crate(identifier = id, displayName = "&e&l$label Crate", linkedKeysIds = mutableListOf(id)).also { save(it) }
    }

    fun createKey(rawId: String): Key? {
        val id = slug(rawId)
        if (id in keys) return null
        return Key(identifier = id, displayName = "&e$id Key").also { save(it) }
    }

    fun cloneCrate(source: Crate, rawId: String): Crate? {
        val id = slug(rawId)
        if (id in crates) return null
        val copy = gson.fromJson(gson.toJson(source), Crate::class.java)
        copy.identifier = id
        copy.legacyNames = null
        save(copy)
        return copy
    }

    fun cloneAnimation(sourceId: String, rawId: String): String? {
        val id = slug(rawId).uppercase()
        val source = animations[sourceId.uppercase()] ?: return null
        if (id in animations) return null
        save(id, gson.fromJson(gson.toJson(source), AnimationFile::class.java))
        return id
    }

    fun delete(crate: Crate) {
        crates.remove(crate.identifier)
        File(cratesDir, "${crate.identifier}.json").delete()
        legacy.remove(crate.identifier)?.let { retire(it) }
        if (locations.values.removeIf { it == crate.identifier }) saveLocations()
        Holograms.rebuild()
    }

    fun delete(key: Key) {
        keys.remove(key.identifier)
        keyFile(key.identifier).delete()
        crates.values.filter { it.linkedKeysIds.remove(key.identifier) }.forEach { save(it) }
    }

    /** A built-in comes back as its default on the next reload; anything else is gone. */
    fun deleteAnimation(id: String) {
        animations.remove(id.uppercase())
        animationFile(id).delete()
    }

    fun place(pos: WorldBlockPos, crate: Crate) {
        locations[pos] = crate.identifier
        saveLocations()
    }

    fun unplace(pos: WorldBlockPos): Boolean {
        if (locations.remove(pos) == null) return false
        saveLocations()
        return true
    }

    private fun saveLocations() {
        reindex()
        write(locationsFile, locations.map { (pos, id) -> Location(id, pos.worldId, pos.pos.x, pos.pos.y, pos.pos.z) })
        Holograms.rebuild()
    }
}
