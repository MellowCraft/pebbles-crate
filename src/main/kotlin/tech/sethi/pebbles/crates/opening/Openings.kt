package tech.sethi.pebbles.crates.opening

import net.fabricmc.loader.api.FabricLoader
import net.minecraft.component.DataComponentTypes
import net.minecraft.entity.EntityType
import net.minecraft.inventory.SimpleInventory
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.network.packet.s2c.play.EntitiesDestroyS2CPacket
import net.minecraft.network.packet.s2c.play.EntitySpawnS2CPacket
import net.minecraft.network.packet.s2c.play.ParticleS2CPacket
import net.minecraft.network.packet.s2c.play.PlaySoundS2CPacket
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.registry.Registries
import net.minecraft.screen.GenericContainerScreenHandler
import net.minecraft.screen.ScreenHandler
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.screen.SimpleNamedScreenHandlerFactory
import net.minecraft.screen.slot.SlotActionType
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundCategory
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import net.minecraft.util.math.Vec3d
import org.slf4j.LoggerFactory
import tech.sethi.pebbles.crates.PebblesCrate
import tech.sethi.pebbles.crates.config.GlobalConfigManager
import tech.sethi.pebbles.crates.config.Messages
import tech.sethi.pebbles.crates.display.FakeDisplay
import tech.sethi.pebbles.crates.data.Progress
import tech.sethi.pebbles.crates.display.Holograms
import tech.sethi.pebbles.crates.gui.Editor
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.AnimationFile
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.OpenCost
import tech.sethi.pebbles.crates.model.Rarity
import tech.sethi.pebbles.crates.model.Reward
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.model.fillPlaceholders
import tech.sethi.pebbles.crates.util.PermissionUtil
import tech.sethi.pebbles.crates.util.WorldBlockPos
import tech.sethi.pebbles.crates.util.styledText
import java.util.UUID
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** The six chest sizes, by row count minus one. */
val CHEST_TYPES: List<ScreenHandlerType<GenericContainerScreenHandler>> = listOf(
    ScreenHandlerType.GENERIC_9X1,
    ScreenHandlerType.GENERIC_9X2,
    ScreenHandlerType.GENERIC_9X3,
    ScreenHandlerType.GENERIC_9X4,
    ScreenHandlerType.GENERIC_9X5,
    ScreenHandlerType.GENERIC_9X6
)

/**
 * The one path that opens a crate: clicking the block, `/crates open`, and the editor's test button
 * all end up in [tryOpen].
 *
 * An opening belongs to the player, not to the block. Each one is a [Session] with its own script,
 * its own GUI and its own packet-only display entities, so any number of players can be mid-opening
 * on the same crate - unless the crate turns `simultaneous-openings` off, in which case the block is
 * held by one opener at a time and everyone nearby watches.
 */
object Openings {
    private val logger = LoggerFactory.getLogger("pebbles-crates")

    private val sessions = LinkedHashMap<UUID, Session>()
    private val busy = HashMap<WorldBlockPos, UUID>()
    private val lastOpened = HashMap<Pair<UUID, String>, Long>()

    /** How far from a placed crate `/crates open` will still play its in-world effects. */
    private const val NEAREST_RANGE_SQUARED = 32.0 * 32.0

    val PRE_OPEN = listOf("NONE", "DEFAULT", "CRACK", "LIGHTNING", "FIRE", "BLASTING", "SONIC_BOOM")

    /** Name to (particle, or null for config.json's reward particle) and whether it winds upward. */
    val DISPLAYS: Map<String, Pair<String?, Boolean>> = linkedMapOf(
        "NONE" to (null to false),
        "DEFAULT" to (null to false),
        "HELIX" to ("minecraft:end_rod" to true),
        "FIRE_SPIRAL" to ("minecraft:flame" to true),
        "SMOKE_SPIRAL" to ("minecraft:large_smoke" to true),
        "FIREWORK" to ("minecraft:firework" to false),
    )

    /** Whole seconds until this player may open this crate again. */
    fun cooldownLeft(player: ServerPlayerEntity, crate: Crate): Long {
        if (crate.openCooldown <= 0) return 0
        val last = lastOpened[player.uuid to crate.identifier] ?: return 0
        return ((last + crate.openCooldown * 1000L - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)
    }

    /** The rewards a roll can land on: enabled, within their win limits, and - with a player - permitted. */
    fun rollable(player: ServerPlayerEntity?, crate: Crate): List<Reward> = crate.rewards.values.filter { reward ->
        reward.enabled && reward.weight > 0 && Progress.available(player?.uuid, crate, reward) && (player == null || reward.requiredPermissions.all { PermissionUtil.has(player, it) })
    }

    fun rarityOf(reward: Reward): Rarity? = reward.rarity?.let { Store.rarities[it] }

    /**
     * What each reward in [pool] weighs in a roll. A reward with a rarity does not compete on its
     * own weight: its tier as a whole weighs what rarities.json says, and the reward's weight only
     * decides its share of that tier. Adding a tenth common reward therefore never makes the
     * legendary one rarer.
     */
    fun weights(pool: List<Reward>): List<Double> {
        val tierTotals = pool.filter { rarityOf(it) != null }.groupBy { it.rarity }.mapValues { (_, tier) -> tier.sumOf { it.weight } }
        return pool.map { reward ->
            val rarity = rarityOf(reward)
            if (rarity == null) reward.weight else rarity.weight * reward.weight / tierTotals.getValue(reward.rarity)
        }
    }

    fun roll(pool: List<Reward>): Reward? {
        val weights = weights(pool)
        val total = weights.sum()
        if (total <= 0) return null
        var at = Random.nextDouble(total)
        pool.forEachIndexed { index, reward ->
            at -= weights[index]
            if (at < 0) return reward
        }
        return pool.last()
    }

    /** A reward's share of the crate, as a percentage. */
    fun chance(crate: Crate, reward: Reward): Double {
        val pool = rollable(null, crate)
        val index = pool.indexOf(reward)
        val weights = weights(pool)
        val total = weights.sum()
        return if (index >= 0 && total > 0) weights[index] / total * 100 else 0.0
    }

    /** The reward an opening lands on: one the crate owes this player by now, or else a roll. */
    private fun pick(player: ServerPlayerEntity, crate: Crate): Reward? {
        val pool = rollable(player, crate)
        return Progress.guaranteed(player.uuid, crate, pool) ?: roll(pool)
    }

    fun costText(cost: OpenCost): String = when (cost.engine.uppercase()) {
        "XP_LEVELS" -> Messages.raw("crate.cost-levels", "amount" to "${cost.amount.toInt()}")
        "ECONOMY" -> if (economyLoaded) EconomyHook.format(cost) else "${cost.amount}"
        else -> ""
    }

    private val economyLoaded by lazy { FabricLoader.getInstance().isModLoaded("common-economy-api") }

    private fun charge(player: ServerPlayerEntity, cost: OpenCost): Boolean = when (cost.engine.uppercase()) {
        "XP_LEVELS" -> (player.experienceLevel >= cost.amount.toInt()).also { if (it) player.addExperienceLevels(-cost.amount.toInt()) }
        "ECONOMY" -> economyLoaded && EconomyHook.take(player, cost)
        else -> true
    }

    /**
     * Takes what one opening costs: keys, the open cost, or - with `key-skips-cost` - whichever of
     * the two the player has. The cost is charged before keys are touched, so falling short on one
     * never eats the other. Says why when it returns false, unless [quiet].
     */
    private fun pay(player: ServerPlayerEntity, crate: Crate, quiet: Boolean = false): Boolean {
        val cost = crate.openCost
        val hasKeys = Keys.count(player, crate) >= crate.keysPerOpening.coerceAtLeast(1)

        fun shortOfKeys(): Boolean {
            if (!quiet) player.sendMessage(Keys.missingText(crate), false)
            return false
        }

        fun payCost(): Boolean {
            if (charge(player, cost)) return true
            if (!quiet) Messages.send(player, "crate.cannot-afford", "cost" to costText(cost), "crate_name" to crate.displayName)
            return false
        }

        if (cost.active && cost.keySkipsCost) {
            return if (crate.keyRequired && hasKeys) Keys.take(player, crate) else payCost()
        }
        if (crate.keyRequired && !hasKeys) return shortOfKeys()
        if (cost.active && !payCost()) return false
        return !crate.keyRequired || Keys.take(player, crate) || shortOfKeys()
    }

    /** The checks every way of opening shares. Says why when it returns false. */
    private fun mayOpen(player: ServerPlayerEntity, crate: Crate): Boolean {
        fun deny(key: String, vararg placeholders: Pair<String, String>): Boolean {
            Messages.send(player, key, *placeholders)
            return false
        }
        if (player.uuid in sessions) return deny("crate.already-opening")
        if (!crate.enabled) return deny("crate.disabled")
        val node = crate.permission.permission.ifBlank { "pebbles.crate.${crate.identifier}" }
        if (crate.permission.required && !PermissionUtil.has(player, node)) return deny("crate.no-permission")
        val wait = cooldownLeft(player, crate)
        if (wait > 0) return deny("crate.cooldown", "seconds" to "$wait")
        return true
    }

    /** The closest placed crate of this type near the player, for openings that start from a command. */
    fun nearest(player: ServerPlayerEntity, crate: Crate): WorldBlockPos? =
        Store.byWorld[PebblesCrate.getWorldId(player.world)].orEmpty()
            .filter { Store.locations[it] == crate.identifier }
            .minByOrNull { it.pos.getSquaredDistance(player.pos) }
            ?.takeIf { it.pos.getSquaredDistance(player.pos) <= NEAREST_RANGE_SQUARED }

    /**
     * [pos] null means there is no block to animate at: GUI animations still play, in-world ones are
     * skipped. A [test] opening costs nothing and gives nothing.
     */
    fun tryOpen(
        player: ServerPlayerEntity, crate: Crate, pos: WorldBlockPos?, test: Boolean = false, animationId: String? = null
    ): Boolean {
        if (test) {
            if (player.uuid in sessions) {
                Messages.send(player, "crate.already-opening")
                return false
            }
        } else if (!mayOpen(player, crate)) return false

        if (pos != null && !crate.simultaneousOpenings && pos in busy) {
            Messages.send(player, "crate.in-use")
            return false
        }

        val reward = (if (test) roll(rollable(player, crate)) else pick(player, crate)) ?: run {
            Messages.send(player, "crate.no-prizes")
            return false
        }

        // Picked before anything is taken, so a crate with nothing to give cannot eat a key.
        if (!test) {
            if (!pay(player, crate)) return false
            Progress.record(player.uuid, player.gameProfile.name, crate, reward)
            // From here until the reward is handed over, a crash would otherwise lose it.
            Progress.begin(player.uuid, crate, reward)
            lastOpened[player.uuid to crate.identifier] = System.currentTimeMillis()
        }

        sessions[player.uuid] = Session(player, crate, reward, pos, test, animationId)
        if (pos != null && !crate.simultaneousOpenings) busy[pos] = player.uuid
        return true
    }

    /**
     * Opens the crate up to [requested] times at once, with no animation: every reward is given on
     * the spot and the player is shown what they got. Each opening is picked after the one before
     * it has been counted, so win limits and guarantees hold inside the batch too.
     */
    fun massOpen(player: ServerPlayerEntity, crate: Crate, requested: Int): Boolean {
        if (!mayOpen(player, crate)) return false
        if (!crate.massOpening.enabled || crate.selective) {
            Messages.send(player, "crate.mass-disabled")
            return false
        }

        val won = LinkedHashMap<Reward, Int>()
        var opened = 0
        while (opened < requested.coerceAtMost(crate.massOpening.maxAmount)) {
            val reward = pick(player, crate)
            if (reward == null) {
                if (opened == 0) Messages.send(player, "crate.no-prizes")
                break
            }
            if (!pay(player, crate, quiet = opened > 0)) break
            Progress.record(player.uuid, player.gameProfile.name, crate, reward)
            award(player, crate, reward, quiet = true)
            won.merge(reward, 1, Int::plus)
            opened++
        }
        if (opened == 0) return false

        lastOpened[player.uuid to crate.identifier] = System.currentTimeMillis()
        Messages.send(player, "crate.mass-result", "amount" to "$opened", "crate_name" to crate.displayName)
        Editor.summary(player, won)
        return true
    }

    /** A SELECTIVE crate: the player takes the reward they clicked, for its own price in keys. */
    fun select(player: ServerPlayerEntity, crate: Crate, reward: Reward): Boolean {
        if (!mayOpen(player, crate)) return false
        if (reward !in rollable(player, crate)) {
            Messages.send(player, "crate.reward-unavailable")
            return false
        }
        val price = reward.requiredKeys.coerceAtLeast(1)
        if (crate.keyRequired && !Keys.take(player, crate, price)) {
            player.sendMessage(Keys.missingText(crate, price), false)
            return false
        }
        Progress.record(player.uuid, player.gameProfile.name, crate, reward)
        lastOpened[player.uuid to crate.identifier] = System.currentTimeMillis()
        award(player, crate, reward)
        return true
    }

    /**
     * Messages, broadcast and commands for a won reward. Also what `/crates giveReward` runs.
     * [quiet] leaves out the line to the winner, for a batch that is summed up in one screen instead.
     */
    fun award(player: ServerPlayerEntity, crate: Crate, reward: Reward, quiet: Boolean = false) {
        val who = player.gameProfile.name
        val prize = reward.name()
        val rarity = rarityOf(reward)?.displayName.orEmpty()
        fun text(raw: String) = styledText(fillPlaceholders(raw, who, prize, crate.displayName, rarity))

        if (reward.allowWinMessage && !quiet) {
            (reward.winMessage ?: Messages.raw("reward.won")).takeIf { it.isNotBlank() }
                ?.let { player.sendMessage(text(it), false) }
        }
        if (reward.broadcast) {
            (reward.broadcastMessage ?: crate.broadcast.message).takeIf { it.isNotBlank() }
                ?.let { player.server.playerManager.broadcast(text(it), false) }
        }

        val server = player.server
        val source = server.commandSource
            .withLevel(4)
            .withSilent()   

        for (command in reward.winCommands) {
            val line = fillPlaceholders(command, who, prize, crate.displayName).removePrefix("/")
            try {
                server.commandManager.executeWithPrefix(source, line)
            } catch (e: Exception) {
                logger.warn("[Pebbles-Crates] Reward command '$line' of crate '${crate.identifier}' failed: ${e.message}")
                Messages.send(player, "crate.command-failed", "command" to command)
            }
        }
    }

    fun tick() {
        if (sessions.isEmpty()) return
        for (session in sessions.values.toList()) {
            val running = try {
                !session.player.isDisconnected && session.script.hasNext()
            } catch (e: Exception) {
                logger.error("[Pebbles-Crates] An opening animation failed; the reward is given without it", e)
                false
            }
            if (running) session.script.next() else finish(session)
        }
    }

    /** Whoever leaves mid-animation gets their reward on the way out rather than losing the key. */
    fun quit(player: ServerPlayerEntity) {
        sessions[player.uuid]?.let { finish(it) }
        lastOpened.keys.removeIf { it.first == player.uuid && cooldownLeftFor(it) <= 0 }
    }

    private fun cooldownLeftFor(entry: Pair<UUID, String>): Long {
        val seconds = Store.crates[entry.second]?.openCooldown ?: return 0
        return (lastOpened[entry] ?: return 0) + seconds * 1000L - System.currentTimeMillis()
    }

    private fun finish(session: Session) {
        sessions.remove(session.player.uuid)
        session.pos?.let { if (busy[it] == session.player.uuid) busy.remove(it) }
        try {
            session.end()
        } catch (e: Exception) {
            logger.error("[Pebbles-Crates] Could not finish an opening cleanly", e)
        }
    }

    /** Server stop: every opening still running pays out now. */
    fun clear() {
        sessions.values.toList().forEach { finish(it) }
        busy.clear()
        lastOpened.clear()
    }
}

/**
 * One player's opening, from the pre-open effect to the reward display being taken down.
 *
 * The whole thing is a single [script] advanced once per server tick: a `yield` is "wait a tick",
 * so an animation reads top to bottom as what happens when. Stopping it early is just not asking for
 * the next step - [end] then gives the reward and takes down whatever is on screen.
 */
class Session(
    val player: ServerPlayerEntity,
    private val crate: Crate,
    private val reward: Reward,
    val pos: WorldBlockPos?,
    private val test: Boolean,
    animationId: String?,
) {
    private val animation: AnimationFile? = Store.animation(animationId ?: crate.openingAnimation.open)
    private val pool = Openings.rollable(player, crate)
    private val world = player.serverWorld

    /** The middle of the crate block's top face. */
    private val cx = (pos?.pos?.x ?: 0) + 0.5
    private val cy = (pos?.pos?.y ?: 0) + 1.0
    private val cz = (pos?.pos?.z ?: 0) + 0.5

    /** Fixed as the opening starts: the opener alone, or everyone close enough to watch. */
    private val viewers: List<ServerPlayerEntity> =
        if (pos == null || crate.simultaneousOpenings) listOf(player)
        else (world.players.filter { it.squaredDistanceTo(cx, cy, cz) <= 32.0 * 32.0 } + player).distinct()

    private val displays = ArrayList<FakeDisplay>()
    private var gui: ScreenHandler? = null
    private var awarded = false

    /** Set when the opener closes the animation's GUI: the rest of it is skipped. */
    private var skipped = false

    val script: Iterator<Unit> = iterator { play() }

    private suspend fun SequenceScope<Unit>.play() {
        val physical = pos != null
        if (pos != null) {
            viewers.forEach { Holograms.suppressed += it.uuid to pos }
            preOpen()
        }

        val file = animation
        when (file?.type?.uppercase()) {
            "ROLL" -> if (physical) roll(file)
            "CSGO_GUI" -> csgo(file)
            "SPOTLIGHT_GUI" -> spotlight(file)
            "FLIP_CARDS_GUI" -> flipCards(file)
            "SNAKE_GUI" -> snake(file)
            // The same storm twice: rewards going dark in rings, or colours settling in columns
            "BLACKOUT_GUI" -> storm(file, { randomIcon() }) { slot, win -> maxOf(abs(slot % 9 - win % 9), abs(slot / 9 - win / 9)) }
            "RAINBOW_GUI" -> storm(file, { pane(RAINBOW.random()) }) { slot, win -> abs(slot % 9 - win % 9) }
        }
        closeGui()

        award()
        if (physical) rewardDisplay()
    }

    /** Waits, unless the opener has asked to skip. */
    private suspend fun SequenceScope<Unit>.pause(ticks: Int) {
        repeat(ticks) {
            if (skipped) return
            yield(Unit)
        }
    }

    private suspend fun SequenceScope<Unit>.hold(ticks: Int) {
        repeat(ticks) { yield(Unit) }
    }

    // ---- effects -------------------------------------------------------------------------------

    private fun particle(id: String, x: Double, y: Double, z: Double, count: Int = 1, spread: Float = 0f, speed: Float = 0f) {
        val effect = GlobalConfigManager.particleEffect(id) ?: return
        val packet = ParticleS2CPacket(effect, false, x, y, z, spread, spread, spread, speed, count)
        viewers.forEach { it.networkHandler.sendPacket(packet) }
    }

    /** `id;volume;pitch`. A GUI's sounds are the opener's alone; sounds at the crate reach its viewers. */
    private fun sound(spec: String, atCrate: Boolean = false) {
        if (spec.isBlank()) return
        val parts = spec.split(';').map { it.trim() }
        val event = GlobalConfigManager.soundEvent(parts[0]) ?: return
        val volume = parts.getOrNull(1)?.toFloatOrNull() ?: 1f
        val pitch = parts.getOrNull(2)?.toFloatOrNull() ?: 1f
        val entry = Registries.SOUND_EVENT.getEntry(event)

        if (atCrate && pos != null) {
            val packet = PlaySoundS2CPacket(entry, SoundCategory.BLOCKS, cx, cy, cz, volume, pitch, Random.nextLong())
            viewers.forEach { it.networkHandler.sendPacket(packet) }
        } else {
            player.networkHandler.sendPacket(
                PlaySoundS2CPacket(entry, SoundCategory.MASTER, player.x, player.y, player.z, volume, pitch, Random.nextLong())
            )
        }
    }

    private fun spawn(display: FakeDisplay): FakeDisplay {
        displays += display
        viewers.forEach { display.show(it) }
        return display
    }

    private fun remove(display: FakeDisplay) {
        displays -= display
        viewers.forEach { display.hide(it) }
    }

    private fun randomIcon(): ItemStack = (Openings.roll(pool) ?: reward).icon()

    private fun glint(stack: ItemStack): ItemStack =
        stack.copy().apply { set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true) }

    private fun pane(id: String): ItemStack {
        val item = Identifier.tryParse(id)?.let { Registries.ITEM.get(it) }?.takeIf { it != Items.AIR }
            ?: Items.GRAY_STAINED_GLASS_PANE
        return ItemStack(item).apply { set(DataComponentTypes.CUSTOM_NAME, Text.literal(" ")) }
    }

    // ---- the GUI -------------------------------------------------------------------------------

    private fun openGui(file: AnimationFile): SimpleInventory {
        val rows = file.rows.coerceIn(1, 6)
        val inventory = SimpleInventory(rows * 9)
        for (slot in 0 until inventory.size()) inventory.setStack(slot, pane(file.filler))
        file.slots.markers.filter { it in 0 until inventory.size() }.forEach { inventory.setStack(it, pane(file.marker)) }

        val title = styledText(fillPlaceholders(file.title, player.gameProfile.name, reward.name(), crate.displayName))
        player.openHandledScreen(SimpleNamedScreenHandlerFactory({ syncId, playerInventory, _ ->
            object : GenericContainerScreenHandler(CHEST_TYPES[rows - 1], syncId, playerInventory, inventory, rows) {
                // Nothing in here can be taken, moved or shift-clicked out
                override fun onSlotClick(slot: Int, button: Int, action: SlotActionType, clicker: PlayerEntity) {}
                override fun quickMove(clicker: PlayerEntity, slot: Int): ItemStack = ItemStack.EMPTY

                override fun onClosed(closer: PlayerEntity) {
                    super.onClosed(closer)
                    if (gui === this) skipped = true
                }
            }.also { gui = it }
        }, title))

        sound(file.sounds.start)
        return inventory
    }

    private fun closeGui() {
        val open = gui ?: return
        gui = null
        skipped = false
        if (player.currentScreenHandler === open) player.closeHandledScreen()
    }

    /** The slots in [file]'s track that actually exist at its size, so a bad file cannot throw. */
    private fun track(file: AnimationFile): List<Int> =
        file.slots.track.filter { it in 0 until file.rows.coerceIn(1, 6) * 9 }.ifEmpty { listOf(0) }

    /** How long a step lasts: the base pace, stretched a tick more for each of the final steps. */
    private fun stepTicks(file: AnimationFile, step: Int, steps: Int): Int =
        file.timing.ticksPerStep.coerceAtLeast(1) + (step - (steps - file.timing.slowDownSteps)).coerceAtLeast(0)

    /**
     * Rewards slide along the track and stop with the prize on the winning slot. A ring-shaped track
     * makes it a carousel, a one-slot track makes it a flash cycle - same animation.
     */
    private suspend fun SequenceScope<Unit>.csgo(file: AnimationFile) {
        val inventory = openGui(file)
        val track = track(file)
        val winIndex = track.indexOf(file.slots.winning).takeIf { it >= 0 } ?: (track.size / 2)
        val steps = file.timing.spinSteps.coerceAtLeast(1)
        val strip = List(steps + track.size) { if (it == steps + winIndex) reward.icon() else randomIcon() }
        val background = (0 until inventory.size()) - track.toSet() - file.slots.markers.toSet()

        for (step in 0..steps) {
            if (skipped) break
            track.forEachIndexed { index, slot -> inventory.setStack(slot, strip[step + index]) }
            if (file.rainbowFiller) {
                background.forEach { inventory.setStack(it, pane(RAINBOW[(step + it) % RAINBOW.size])) }
            }
            sound(file.sounds.tick)
            pause(stepTicks(file, step, steps))
        }

        if (skipped) return
        inventory.setStack(track[winIndex], glint(reward.icon()))
        sound(file.sounds.win)
        pause(file.timing.resultHoldTicks)
    }

    /** Rewards sit still along the track while a highlight runs over them and stops on the prize. */
    private suspend fun SequenceScope<Unit>.spotlight(file: AnimationFile) {
        val inventory = openGui(file)
        val track = track(file)
        val winIndex = Random.nextInt(track.size)
        val icons = List(track.size) { if (it == winIndex) reward.icon() else randomIcon() }
        // Whole laps, then on to the prize, so the last step always lands on it
        val steps = (file.timing.spinSteps / track.size + 1) * track.size + winIndex

        for (step in 0..steps) {
            if (skipped) break
            val lit = step % track.size
            track.forEachIndexed { index, slot -> inventory.setStack(slot, if (index == lit) glint(icons[index]) else icons[index]) }
            sound(file.sounds.tick)
            pause(stepTicks(file, step, steps))
        }

        if (skipped) return
        track.forEachIndexed { index, slot -> if (index != winIndex) inventory.setStack(slot, pane(file.filler)) }
        sound(file.sounds.win)
        pause(file.timing.resultHoldTicks)
    }

    /** Face-down cards turn over and vanish one at a time; the last one standing is the prize. */
    private suspend fun SequenceScope<Unit>.flipCards(file: AnimationFile) {
        val inventory = openGui(file)
        val cards = track(file).shuffled()
        val pace = file.timing.ticksPerStep.coerceAtLeast(1)
        cards.forEach { inventory.setStack(it, pane(file.marker)) }
        pause(pace * 3)

        for (slot in cards.dropLast(1)) {
            if (skipped) break
            inventory.setStack(slot, randomIcon())
            sound(file.sounds.tick)
            pause(pace * 3)
            inventory.setStack(slot, pane(file.filler))
            pause(pace)
        }

        if (skipped) return
        inventory.setStack(cards.last(), glint(reward.icon()))
        sound(file.sounds.win)
        pause(file.timing.resultHoldTicks)
    }

    /** A trail runs in from each end of the track; where they meet is the prize. */
    private suspend fun SequenceScope<Unit>.snake(file: AnimationFile) {
        val inventory = openGui(file)
        val track = track(file)
        val meet = track.indexOf(file.slots.winning).takeIf { it >= 0 } ?: (track.size / 2)
        val pace = file.timing.ticksPerStep.coerceAtLeast(1)

        for (step in 0 until maxOf(meet, track.size - 1 - meet)) {
            if (skipped) break
            // Each head shows a reward for one step and leaves a marker behind it
            val left = step
            val right = track.size - 1 - step
            if (left < meet) {
                inventory.setStack(track[left], randomIcon())
                if (left > 0) inventory.setStack(track[left - 1], pane(file.marker))
            }
            if (right > meet) {
                inventory.setStack(track[right], randomIcon())
                if (right < track.size - 1) inventory.setStack(track[right + 1], pane(file.marker))
            }
            sound(file.sounds.tick)
            pause(pace)
        }

        if (skipped) return
        listOf(meet - 1, meet + 1).filter { it in track.indices }.forEach { inventory.setStack(track[it], pane(file.marker)) }
        inventory.setStack(track[meet], glint(reward.icon()))
        sound(file.sounds.win)
        pause(file.timing.resultHoldTicks)
    }

    /**
     * Every slot churns with whatever [churn] makes, then the screen settles from the outside in:
     * the slots furthest from the winning one (by [distance]) go quiet first, the prize appears last.
     */
    private suspend fun SequenceScope<Unit>.storm(file: AnimationFile, churn: () -> ItemStack, distance: (slot: Int, win: Int) -> Int) {
        val inventory = openGui(file)
        val all = 0 until inventory.size()
        val win = file.slots.winning.coerceIn(all)
        val pace = file.timing.ticksPerStep.coerceAtLeast(1)

        for (step in 0 until file.timing.spinSteps) {
            if (skipped) break
            all.forEach { inventory.setStack(it, churn()) }
            sound(file.sounds.tick)
            pause(pace)
        }
        for (ring in all.maxOf { distance(it, win) } downTo 1) {
            if (skipped) break
            all.forEach { slot ->
                val away = distance(slot, win)
                if (away == ring) inventory.setStack(slot, pane(file.filler)) else if (away < ring) inventory.setStack(slot, churn())
            }
            sound(file.sounds.tick)
            pause(pace * 2)
        }

        if (skipped) return
        inventory.setStack(win, glint(reward.icon()))
        sound(file.sounds.win)
        pause(file.timing.resultHoldTicks)
    }

    // ---- in the world --------------------------------------------------------------------------

    private fun itemDisplay(stack: ItemStack, scale: Float) =
        FakeDisplay(world, EntityType.ITEM_DISPLAY, cx, cy + 0.75, cz).set(FakeDisplay.itemNbt(stack, scale))

    /** The animation this mod has always had: rewards flick past above the block. */
    private suspend fun SequenceScope<Unit>.roll(file: AnimationFile) {
        sound(file.sounds.start, atCrate = true)
        val display = spawn(itemDisplay(randomIcon(), 1f))
        repeat(file.timing.spinSteps.coerceAtLeast(0)) { step ->
            display.set(FakeDisplay.itemNbt(randomIcon(), 1f))
            viewers.forEach { display.sync(it) }
            sound(file.sounds.tick, atCrate = true)
            hold(stepTicks(file, step, file.timing.spinSteps))
        }
        remove(display)
        sound(file.sounds.win, atCrate = true)
    }

    private suspend fun SequenceScope<Unit>.preOpen() {
        when (crate.openingAnimation.preOpen.uppercase()) {
            "DEFAULT" -> {
                sound("minecraft:block.chest.open;0.8;1.0", atCrate = true)
                repeat(15) {
                    particle("minecraft:crit", cx, cy + 0.2, cz, 3, 0.3f, 0.1f)
                    yield(Unit)
                }
            }

            "CRACK" -> repeat(3) {
                sound("minecraft:block.stone.break;1.0;0.8", atCrate = true)
                particle("minecraft:poof", cx, cy - 0.3, cz, 8, 0.4f, 0.02f)
                hold(7)
            }

            "LIGHTNING" -> {
                // A bolt only the viewers' clients know about: no fire, no damage, no charged creepers
                val bolt = EntityType.LIGHTNING_BOLT.create(world) ?: return
                val packet = EntitySpawnS2CPacket(
                    bolt.id, bolt.uuid, cx, cy - 1.0, cz, 0f, 0f, EntityType.LIGHTNING_BOLT, 0, Vec3d.ZERO, 0.0
                )
                viewers.forEach { it.networkHandler.sendPacket(packet) }
                sound("minecraft:entity.lightning_bolt.thunder;1.0;1.0", atCrate = true)
                hold(15)
                viewers.forEach { it.networkHandler.sendPacket(EntitiesDestroyS2CPacket(bolt.id)) }
            }

            "FIRE" -> {
                sound("minecraft:item.firecharge.use;1.0;1.0", atCrate = true)
                repeat(30) { tick ->
                    val angle = tick * 0.6
                    particle("minecraft:flame", cx + cos(angle), cy - 0.5, cz + sin(angle), 2, 0.05f, 0.01f)
                    particle("minecraft:flame", cx - cos(angle), cy - 0.5, cz - sin(angle), 2, 0.05f, 0.01f)
                    yield(Unit)
                }
            }

            "BLASTING" -> {
                sound("minecraft:entity.generic.explode;0.8;1.2", atCrate = true)
                particle("minecraft:explosion", cx, cy, cz, 3, 0.4f)
                hold(10)
            }

            "SONIC_BOOM" -> {
                sound("minecraft:entity.warden.sonic_boom;0.8;1.0", atCrate = true)
                particle("minecraft:sonic_boom", cx, cy + 0.5, cz)
                hold(15)
            }
        }
    }

    /** The prize itself above the crate, named, with whichever effect the crate picked. */
    private suspend fun SequenceScope<Unit>.rewardDisplay() {
        val settings = crate.openingAnimation
        val name = settings.display.uppercase()
        if (name == "NONE") return
        val (ownParticle, spiral) = Openings.DISPLAYS[name] ?: (null to false)
        val particleId = settings.displayParticle ?: ownParticle ?: GlobalConfigManager.particles.reward

        val scale = settings.displayScale.toFloat()
        val item = spawn(itemDisplay(reward.icon(), scale))
        val label = spawn(
            FakeDisplay(world, EntityType.TEXT_DISPLAY, cx, cy + 0.75 + 0.45 * scale, cz).set(
                FakeDisplay.textNbt(styledText(reward.name()))
            )
        )

        if (!spiral) particle(particleId, cx, cy - 0.3, cz, GlobalConfigManager.particles.rewardCount, 0f, 0.1f)
        if (name == "FIREWORK") sound("minecraft:entity.firework_rocket.twinkle;1.0;1.0", atCrate = true)

        // An animation with a win sound of its own has already announced the prize.
        if (animation?.sounds?.win.isNullOrBlank()) {
            val chord = GlobalConfigManager.animation
            repeat(chord.rewardSoundRepeats) {
                chord.rewardSounds.forEach { sound("${it.id};${it.volume};${it.pitch}", atCrate = true) }
            }
        }

        repeat(settings.displayTicks.coerceAtLeast(0)) { tick ->
            if (spiral) {
                val angle = tick * 0.5
                val height = cy + (tick % 40) / 40.0 * 1.6
                particle(particleId, cx + cos(angle) * 0.7, height, cz + sin(angle) * 0.7)
                particle(particleId, cx - cos(angle) * 0.7, height, cz - sin(angle) * 0.7)
            }
            yield(Unit)
        }
        remove(item)
        remove(label)
    }

    // ---- ending --------------------------------------------------------------------------------

    private fun award() {
        if (awarded) return
        awarded = true
        if (test) {
            Messages.send(player, "crate.test-result", "prize_name" to reward.name())
            return
        }
        Progress.done(player.uuid)
        Openings.award(player, crate, reward)
    }

    /** Safe to call at any point: gives the reward if it has not been given, and clears the screen. */
    fun end() {
        closeGui()
        award()
        displays.forEach { display -> viewers.forEach { display.hide(it) } }
        displays.clear()
        if (pos != null) viewers.forEach { Holograms.suppressed -= it.uuid to pos }
    }

    private companion object {
        val RAINBOW = listOf("red", "orange", "yellow", "lime", "light_blue", "blue", "purple", "magenta").map {
            "minecraft:${it}_stained_glass_pane"
        }
    }
}
