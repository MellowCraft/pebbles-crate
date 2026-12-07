package tech.sethi.pebbles.crates

import net.fabricmc.api.ModInitializer
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.AttackBlockCallback
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.item.ItemStack
import net.minecraft.nbt.NbtElement
import net.minecraft.nbt.NbtOps
import net.minecraft.registry.RegistryOps
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.server.world.ServerWorld
import net.minecraft.util.ActionResult
import net.minecraft.util.Hand
import net.minecraft.util.TypedActionResult
import net.minecraft.world.World
import org.slf4j.LoggerFactory
import tech.sethi.pebbles.crates.commands.CommandCooldowns
import tech.sethi.pebbles.crates.commands.CrateCommand
import tech.sethi.pebbles.crates.commands.KeyCommand
import tech.sethi.pebbles.crates.config.EditorLang
import tech.sethi.pebbles.crates.config.GlobalConfigManager
import tech.sethi.pebbles.crates.config.Messages
import tech.sethi.pebbles.crates.data.Progress
import tech.sethi.pebbles.crates.display.Holograms
import tech.sethi.pebbles.crates.gui.Editor
import tech.sethi.pebbles.crates.gui.Prompts
import tech.sethi.pebbles.crates.hooks.PlaceholderHook
import tech.sethi.pebbles.crates.keys.KeyManager
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.opening.Openings
import tech.sethi.pebbles.crates.particles.CrateParticles
import tech.sethi.pebbles.crates.util.PermissionUtil
import tech.sethi.pebbles.crates.util.TickHandler
import tech.sethi.pebbles.crates.util.WorldBlockPos
import java.util.UUID

object PebblesCrate : ModInitializer {
    private val logger = LoggerFactory.getLogger("pebbles-crates")
    const val MOD_ID = "pebbles_crate"

    /** A held mouse button repeats the click every few ticks; one press is one action. */
    private const val CLICK_DEBOUNCE_TICKS = 8L
    private val lastClick = HashMap<UUID, Long>()

    /** Long enough after joining for the client to be ready to hear about what it is given. */
    private const val JOIN_DELIVERY_TICKS = 40L

    /** Whether the Text Placeholder API is installed; its classes may only be touched when it is. */
    val placeholderApi: Boolean by lazy { FabricLoader.getInstance().isModLoaded("placeholder-api") }

    var server: MinecraftServer? = null

    var nbtOps: RegistryOps<NbtElement>? = null

    /** "namespace:path", e.g. "minecraft:overworld". */
    fun getWorldId(world: World): String = world.registryKey.value.toString()

    override fun onInitialize() {
        logger.info("Initializing Pebbles Loot Crates!")

        TickHandler.register()

        CommandRegistrationCallback.EVENT.register { dispatcher, _, _ ->
            CrateCommand.register(dispatcher)
            KeyCommand.register(dispatcher)
        }

        ServerPlayConnectionEvents.JOIN.register { handler, _, _ ->
            val player = handler.player
            KeyManager.onPlayerJoin(player)
            // Keys granted while they were away, and anything a crash kept from them
            TickHandler.schedule(JOIN_DELIVERY_TICKS) { if (!player.isDisconnected) Progress.deliver(player) }
        }

        ServerPlayConnectionEvents.DISCONNECT.register { handler, _ ->
            val player = handler.player
            // Before the wallet is released: an opening cut short still pays out.
            Openings.quit(player)
            Holograms.forget(player.uuid)
            Prompts.forget(player.uuid)
            lastClick.remove(player.uuid)
            KeyManager.onPlayerQuit(player)
        }

        // A respawned client has forgotten every entity, the packet-only holograms included.
        ServerPlayerEvents.AFTER_RESPAWN.register { _, player, _ -> Holograms.forget(player.uuid) }

        // The editor asks for text in chat; an answer is not a chat message.
        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register { message, sender, _ ->
            !Prompts.answer(sender, message.signedContent)
        }

        // A key is only ever a key: it cannot be eaten, thrown or placed.
        UseItemCallback.EVENT.register { player, world, hand ->
            val stack = player.getStackInHand(hand)
            if (!world.isClient && Keys.isKey(stack)) {
                player.playerScreenHandler.sendContentUpdates()
                return@register TypedActionResult.fail(stack)
            }
            TypedActionResult.pass(ItemStack.EMPTY)
        }

        UseBlockCallback.EVENT.register { player, world, hand, hit ->
            if (world.isClient || player !is ServerPlayerEntity) return@register ActionResult.PASS

            val pos = WorldBlockPos(getWorldId(world), hit.blockPos)
            val crate = Store.crateAt(pos)
            val held = player.getStackInHand(hand)

            if (crate != null) {
                if (hand == Hand.MAIN_HAND) click(player, crate, pos, right = true)
                // Either hand: whatever the block underneath would do on its own never happens.
                return@register ActionResult.FAIL
            }
            if (hand != Hand.MAIN_HAND) {
                return@register if (Keys.isKey(held)) ActionResult.FAIL else ActionResult.PASS
            }

            val placing = Keys.placerCrate(held)
            if (placing != null) {
                if (!PermissionUtil.isAdmin(player)) {
                    Messages.send(player, "crate.no-permission-place")
                    return@register ActionResult.SUCCESS
                }
                Store.place(pos, placing)
                Messages.send(
                    player, "crate.assigned", "crate_name" to placing.identifier, "position" to hit.blockPos.toShortString(),
                    "world" to pos.worldId
                )
                return@register ActionResult.SUCCESS
            }

            if (Keys.isKey(held)) {
                player.playerScreenHandler.sendContentUpdates()
                return@register ActionResult.FAIL
            }
            ActionResult.PASS
        }

        AttackBlockCallback.EVENT.register { player, world, _, blockPos, _ ->
            if (world.isClient || player !is ServerPlayerEntity) return@register ActionResult.PASS

            val pos = WorldBlockPos(getWorldId(world), blockPos)
            if (Store.locations[pos] == null) return@register ActionResult.PASS

            // Shift + left click is how an admin takes a crate off a block; the block itself stays.
            if (player.isSneaking && PermissionUtil.isAdmin(player)) {
                Store.unplace(pos)
                Messages.send(player, "crate.removed", "position" to blockPos.toShortString(), "world" to pos.worldId)
                return@register ActionResult.FAIL
            }

            Store.crateAt(pos)?.let { click(player, it, pos, right = false) }
            ActionResult.FAIL
        }

        // A block that is a crate cannot be broken by anyone: unplace it first.
        PlayerBlockBreakEvents.BEFORE.register { world, _, blockPos, _, _ ->
            world.isClient || Store.locations[WorldBlockPos(getWorldId(world), blockPos)] == null
        }

        ServerTickEvents.END_SERVER_TICK.register(ServerTickEvents.EndTick { server ->
            for (world in server.worlds) spawnIdleParticles(world)
            CrateParticles.updateTimers()
            Holograms.tick(server)
            Openings.tick()
            Progress.tick()
        })

        ServerLifecycleEvents.SERVER_STARTING.register { server ->
            this.server = server
            nbtOps = server.registryManager.getOps(NbtOps.INSTANCE)
            reloadConfigs()
            Progress.load()
            KeyManager.start(server)
            if (placeholderApi) PlaceholderHook.register()
        }

        // While players and their wallets still exist: openings in flight pay out now.
        ServerLifecycleEvents.SERVER_STOPPING.register {
            Openings.clear()
            Progress.flush()
        }

        // Nothing here survives a world: the singletons outlive an integrated server otherwise.
        ServerLifecycleEvents.SERVER_STOPPED.register {
            KeyManager.stop()
            TickHandler.clear()
            CommandCooldowns.clear()
            Holograms.clear()
            lastClick.clear()
            this.server = null
        }
    }

    private fun click(player: ServerPlayerEntity, crate: Crate, pos: WorldBlockPos, right: Boolean) {
        val now = TickHandler.currentTick
        val previous = lastClick.put(player.uuid, now)
        if (previous != null && now - previous < CLICK_DEBOUNCE_TICKS) return

        when {
            !crate.clicks.opens(right) -> if (crate.clicks.previews(right)) Editor.preview(player, crate)
            crate.selective -> Editor.select(player, crate)
            player.isSneaking && crate.massOpening.enabled -> Editor.massOpen(player, crate, pos)
            else -> Openings.tryOpen(player, crate, pos)
        }
    }

    /** Re-reads every config file from disk. Called at server start and by /crates reload. */
    fun reloadConfigs() {
        GlobalConfigManager.reload()
        Messages.reload()
        EditorLang.reload()
        Store.reload()
    }

    private fun spawnIdleParticles(world: ServerWorld) {
        val players = world.players
        if (players.isEmpty()) return

        val positions = Store.byWorld[getWorldId(world)] ?: return
        val radiusSquared = GlobalConfigManager.particleRadiusSquared

        for (worldPos in positions) {
            val crate = Store.crateAt(worldPos) ?: continue
            if (!crate.enabled) continue

            val pos = worldPos.pos
            // Never load the chunk just to draw particles - a crate nobody can see does not need them
            if (!world.isChunkLoaded(pos.x shr 4, pos.z shr 4)) continue

            // Resolved once per crate rather than once per player: the pattern is the same for everyone.
            val idle = CrateParticles.idleParticlesFor(crate) ?: continue

            for (player in players) {
                if (player.squaredDistanceTo(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5) <= radiusSquared) {
                    CrateParticles.spawnIdleParticles(player, pos, world, idle)
                }
            }
        }
    }
}
