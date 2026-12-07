package tech.sethi.pebbles.crates.display

import net.minecraft.entity.Entity
import net.minecraft.entity.EntityType
import net.minecraft.item.ItemStack
import net.minecraft.nbt.NbtCompound
import net.minecraft.nbt.NbtFloat
import net.minecraft.nbt.NbtList
import net.minecraft.network.packet.s2c.play.EntitiesDestroyS2CPacket
import net.minecraft.network.packet.s2c.play.EntitySpawnS2CPacket
import net.minecraft.network.packet.s2c.play.EntityTrackerUpdateS2CPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.text.Text
import net.minecraft.util.math.Vec3d
import tech.sethi.pebbles.crates.PebblesCrate
import tech.sethi.pebbles.crates.hooks.PlaceholderHook
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.Hologram
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.opening.Openings
import tech.sethi.pebbles.crates.util.TickHandler
import tech.sethi.pebbles.crates.util.WorldBlockPos
import tech.sethi.pebbles.crates.util.styledText
import java.util.UUID

/**
 * A display entity that exists only in the packets sent to the players meant to see it. It is never
 * added to the world, so it cannot be saved, picked up, pushed or left behind by a crash - and two
 * players can be shown different things in the same spot, which is what lets several of them open
 * one crate at once.
 *
 * It is configured with the same NBT `/summon` takes, which is the one public way to set a display
 * entity's fields.
 */
class FakeDisplay(world: ServerWorld, type: EntityType<*>, private val x: Double, private val y: Double, private val z: Double) {
    private val entity: Entity = type.create(world) ?: error("Cannot create a ${type.untranslatedName}")

    fun set(nbt: NbtCompound): FakeDisplay {
        entity.readNbt(nbt)
        entity.setPosition(x, y, z)
        return this
    }

    fun show(player: ServerPlayerEntity) {
        player.networkHandler.sendPacket(
            EntitySpawnS2CPacket(entity.id, entity.uuid, x, y, z, 0f, 0f, entity.type, 0, Vec3d.ZERO, 0.0)
        )
        sync(player)
    }

    /** Re-sends the entity's data after a [set]. */
    fun sync(player: ServerPlayerEntity) {
        entity.dataTracker.changedEntries?.let {
            player.networkHandler.sendPacket(EntityTrackerUpdateS2CPacket(entity.id, it))
        }
    }

    fun hide(player: ServerPlayerEntity) {
        player.networkHandler.sendPacket(EntitiesDestroyS2CPacket(entity.id))
    }

    companion object {
        private fun floats(vararg values: Float) = NbtList().apply { values.forEach { add(NbtFloat.of(it)) } }

        private fun NbtCompound.common(billboard: String, scale: Float) {
            putString("billboard", billboard.lowercase())
            put("brightness", NbtCompound().apply { putInt("sky", 15); putInt("block", 15) })
            put("transformation", NbtCompound().apply {
                put("translation", floats(0f, 0f, 0f))
                put("left_rotation", floats(0f, 0f, 0f, 1f))
                put("scale", floats(scale, scale, scale))
                put("right_rotation", floats(0f, 0f, 0f, 1f))
            })
        }

        fun itemNbt(stack: ItemStack, scale: Float = 1f): NbtCompound = NbtCompound().apply {
            put("item", stack.encodeAllowEmpty(PebblesCrate.server!!.registryManager))
            putString("item_display", "gui")
            common("center", scale * 0.6f)
        }

        fun textNbt(text: Text, style: Hologram? = null): NbtCompound = NbtCompound().apply {
            putString("text", Text.Serialization.toJsonString(text, PebblesCrate.server!!.registryManager))
            // Always present: a text display read without one logs a decode error every time
            putString("alignment", "center")
            common(style?.billboard ?: "center", (style?.scale ?: 1.0).toFloat())
            if (style != null) {
                putBoolean("see_through", style.seeThrough)
                putBoolean("shadow", style.textShadow)
                putByte("text_opacity", style.textOpacity.coerceIn(0, 255).toByte())
                putInt("background", argb(style.background))
            }
        }

        /** `#AARRGGBB`, `#RRGGBB` or `A,R,G,B`; anything unreadable is the vanilla 25% black. */
        fun argb(text: String): Int {
            val value = text.trim()
            return try {
                when {
                    value.contains(',') -> value.split(',').map { it.trim().toInt() and 0xFF }
                        .let { (a, r, g, b) -> (a shl 24) or (r shl 16) or (g shl 8) or b }

                    value.length == 7 -> 0xFF000000.toInt() or value.substring(1).toInt(16)
                    else -> value.substring(1).toLong(16).toInt()
                }
            } catch (e: Exception) {
                0x40000000
            }
        }
    }
}

/**
 * What floats over every placed crate: its hologram text, one [FakeDisplay] per line, and - with
 * `preview-item` - a reward cycling beneath it. All of it is shown to each player as they come near
 * and taken away as they leave, so a line can say something different to everyone looking at it
 * (`%player%`, `%keys%`, `%cooldown%`).
 */
object Holograms {
    private const val RANGE_SQUARED = 48.0 * 48.0
    private const val CHECK_TICKS = 10L
    private const val REFRESH_TICKS = 20L

    /** How many refreshes each previewed reward stays up. */
    private const val PREVIEW_REFRESHES = 2

    /** How far `preview-item` lifts the text to make room for the item under it. */
    private const val PREVIEW_LIFT = 0.75

    private class Holo(
        val lines: List<Pair<String, FakeDisplay>>, val item: FakeDisplay?, val viewers: MutableSet<UUID> = HashSet()
    ) {
        var shown = 0
    }

    private val holos = HashMap<WorldBlockPos, Holo>()

    /** Players for whom one crate's hologram is hidden: it would sit inside their opening animation. */
    val suppressed = HashSet<Pair<UUID, WorldBlockPos>>()

    @Volatile
    private var dirty = false

    /** Any edit to a crate or to where crates stand: everything is taken down and shown afresh. */
    fun rebuild() {
        dirty = true
    }

    /** A player whose client has dropped every entity it knew: a respawn, or a new connection. */
    fun forget(player: UUID) {
        holos.values.forEach { it.viewers.remove(player) }
    }

    fun clear() {
        holos.clear()
        suppressed.clear()
    }

    fun tick(server: MinecraftServer) {
        if (TickHandler.currentTick % CHECK_TICKS != 0L) return

        if (dirty) {
            dirty = false
            for (holo in holos.values) {
                for (viewer in holo.viewers) {
                    val player = server.playerManager.getPlayer(viewer) ?: continue
                    holo.lines.forEach { it.second.hide(player) }
                    holo.item?.hide(player)
                }
            }
            holos.clear()
        }

        val refresh = TickHandler.currentTick % REFRESH_TICKS == 0L

        for (world in server.worlds) {
            val players = world.players
            if (players.isEmpty()) continue

            for (pos in Store.byWorld[PebblesCrate.getWorldId(world)].orEmpty()) {
                val crate = Store.crateAt(pos) ?: continue
                val text = crate.hologram.enabled && crate.hologram.lines.isNotEmpty()
                if (!crate.enabled || (!text && !crate.previewItem)) continue

                val holo = holos.getOrPut(pos) { build(world, pos, crate) }
                val present = HashSet<UUID>()

                // The previewed reward is the same for everyone, so it is advanced once per crate
                val cycled = refresh && holo.item != null && ++holo.shown % PREVIEW_REFRESHES == 0
                if (cycled) previewIcon(crate, holo.shown / PREVIEW_REFRESHES)?.let { holo.item?.set(FakeDisplay.itemNbt(it)) }

                for (player in players) {
                    present += player.uuid
                    val near = player.squaredDistanceTo(
                        pos.pos.x + 0.5, pos.pos.y + 0.5, pos.pos.z + 0.5
                    ) <= RANGE_SQUARED && (player.uuid to pos) !in suppressed

                    if (near && holo.viewers.add(player.uuid)) {
                        holo.lines.forEach { (raw, display) -> display.set(lineNbt(raw, crate, player)).show(player) }
                        holo.item?.show(player)
                    } else if (near && refresh) {
                        // Only lines with a placeholder can have changed since they were sent
                        holo.lines.filter { '%' in it.first }
                            .forEach { (raw, display) -> display.set(lineNbt(raw, crate, player)).sync(player) }
                        if (cycled) holo.item?.sync(player)
                    } else if (!near && holo.viewers.remove(player.uuid)) {
                        holo.lines.forEach { it.second.hide(player) }
                        holo.item?.hide(player)
                    }
                }

                // Whoever changed dimension or logged out took their copy of the entities with them
                holo.viewers.retainAll(present)
            }
        }
    }

    private fun previewIcon(crate: Crate, index: Int): ItemStack? =
        Openings.rollable(null, crate).takeIf { it.isNotEmpty() }?.let { it[index % it.size].icon() }

    private fun build(world: ServerWorld, pos: WorldBlockPos, crate: Crate): Holo {
        val hologram = crate.hologram
        val x = pos.pos.x + 0.5
        val z = pos.pos.z + 0.5
        val gap = hologram.lineGap * hologram.scale
        val base = pos.pos.y + 1.25 + hologram.offset + if (crate.previewItem) PREVIEW_LIFT else 0.0
        val shownLines = if (hologram.enabled) hologram.lines else emptyList()

        // A blank line is only a gap; there is nothing to send for it
        val lines = shownLines.mapIndexedNotNull { index, raw ->
            if (raw.isBlank()) return@mapIndexedNotNull null
            raw to FakeDisplay(world, EntityType.TEXT_DISPLAY, x, base + (shownLines.size - 1 - index) * gap, z)
        }
        val item = if (crate.previewItem) previewIcon(crate, 0)?.let {
            FakeDisplay(world, EntityType.ITEM_DISPLAY, x, pos.pos.y + 1.45, z).set(FakeDisplay.itemNbt(it))
        } else null
        return Holo(lines, item)
    }

    private fun lineNbt(raw: String, crate: Crate, player: ServerPlayerEntity): NbtCompound {
        var text = raw
        if ('%' in text) {
            val server = player.server
            text = text.replace("%name%", crate.displayName).replace("%player%", player.gameProfile.name)
                .replace("%online%", "${server.currentPlayerCount}").replace("%max_online%", "${server.maxPlayerCount}")
                .replace("%cooldown%", "${Openings.cooldownLeft(player, crate)}")
            // Counting keys walks the inventory, so only when a line actually asks for it
            if ("keys%" in text) {
                val keys = "${Keys.count(player, crate)}"
                text = text.replace("%virtual_keys%", keys).replace("%keys%", keys)
            }
        }
        var styled = styledText(text)
        // Whatever is still a %placeholder% may belong to another mod
        if ('%' in text && PebblesCrate.placeholderApi) styled = PlaceholderHook.parse(styled, player)
        return FakeDisplay.textNbt(styled, crate.hologram)
    }
}
