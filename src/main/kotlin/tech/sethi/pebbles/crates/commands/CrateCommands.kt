package tech.sethi.pebbles.crates.commands

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.builder.RequiredArgumentBuilder
import com.mojang.brigadier.context.CommandContext
import com.mojang.authlib.GameProfile
import net.minecraft.command.CommandSource
import net.minecraft.command.argument.BlockPosArgumentType
import net.minecraft.command.argument.EntityArgumentType
import net.minecraft.command.argument.GameProfileArgumentType
import net.minecraft.item.ItemStack
import net.minecraft.server.command.CommandManager.argument
import net.minecraft.server.command.CommandManager.literal
import net.minecraft.server.command.ServerCommandSource
import net.minecraft.server.network.ServerPlayerEntity
import tech.sethi.pebbles.crates.PebblesCrate
import tech.sethi.pebbles.crates.config.Messages
import tech.sethi.pebbles.crates.data.Progress
import tech.sethi.pebbles.crates.gui.Editor
import tech.sethi.pebbles.crates.keys.KeyManager
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.Key
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.opening.Openings
import tech.sethi.pebbles.crates.screenhandlers.keys.KeyBalanceScreenHandler
import tech.sethi.pebbles.crates.util.PermissionUtil
import tech.sethi.pebbles.crates.util.WorldBlockPos
import tech.sethi.pebbles.crates.util.styledText

private typealias Context = CommandContext<ServerCommandSource>

/**
 * `/crates` (also `/crate` and `/pcrates`), named after PhoenixCrates' own commands. Everything but
 * `open`, `preview` and `virtualKeys` needs the admin node.
 *
 * `/padmin givekey <players> <amount> <crate name>` is kept exactly as it was: vote listeners and
 * shop plugins on live servers already run it, and it accepts the names crates had before migration.
 */
object CrateCommand {
    /** A hundred stacks. Beyond this a typo costs the server an inventory full of dropped keys. */
    private const val MAX_KEY_AMOUNT = 6400

    private val admin = { source: ServerCommandSource -> PermissionUtil.isAdmin(source) }

    private fun crateArg(): RequiredArgumentBuilder<ServerCommandSource, String> =
        argument("crate", StringArgumentType.word()).suggests { _, builder -> CommandSource.suggestMatching(Store.crates.keys, builder) }

    private fun keyArg(): RequiredArgumentBuilder<ServerCommandSource, String> =
        argument("key", StringArgumentType.word()).suggests { _, builder -> CommandSource.suggestMatching(Store.keys.keys, builder) }

    private fun amountArg() = argument("amount", IntegerArgumentType.integer(1, MAX_KEY_AMOUNT))

    private fun reply(context: Context, text: String) = context.source.sendFeedback({ styledText("&6[Crates] &7$text") }, false)

    private fun crate(context: Context): Crate? {
        val id = StringArgumentType.getString(context, "crate")
        return Store.crateByName(id) ?: run {
            Messages.sendError(context.source, "command.crate-unknown", "crate_name" to id)
            null
        }
    }

    private fun key(context: Context): Key? {
        val id = StringArgumentType.getString(context, "key")
        return Store.keys[id] ?: run {
            reply(context, "&cThere is no key with the id '$id'.")
            null
        }
    }

    private fun player(context: Context): ServerPlayerEntity? = context.source.player ?: run {
        Messages.sendError(context.source, "command.player-only", "command" to "/crates")
        null
    }

    /** The amount argument where the command was given one, 1 otherwise. */
    private fun amount(context: Context): Int = try {
        IntegerArgumentType.getInteger(context, "amount")
    } catch (e: IllegalArgumentException) {
        1
    }

    /**
     * Keys for whoever was named, online or not. Someone offline - or online with a wallet that has
     * not loaded yet - has theirs queued and handed over when they can take them. Returns how many
     * got keys now and how many were queued.
     */
    private fun giveKeys(context: Context, key: Key, profiles: Collection<GameProfile>, amount: Int): Pair<Int, Int> {
        var given = 0
        var queued = 0
        for (profile in profiles) {
            val player = context.source.server.playerManager.getPlayer(profile.id)
            if (player != null && Keys.give(player, key, amount)) {
                given++
                continue
            }
            Progress.queueKeys(profile.id, profile.name, key.identifier, amount)
            if (player != null) Progress.deliver(player)
            queued++
        }
        return given to queued
    }

    private fun history(context: Context, count: Int): Int {
        val name = StringArgumentType.getString(context, "name")
        val lines = Progress.history(name, count)
        reply(context, if (lines.isEmpty()) "No openings are logged for $name." else "The last ${lines.size} opening(s) by $name:")
        lines.forEach { reply(context, "&f$it") }
        return lines.size
    }

    fun register(dispatcher: CommandDispatcher<ServerCommandSource>) {
        val root = literal("crates")

        // ---- anyone ----
        root.then(literal("open").then(crateArg().executes { context ->
            val player = player(context) ?: return@executes 0
            val crate = crate(context) ?: return@executes 0
            if (!crate.allowOpenCommand) {
                Messages.send(player, "crate.open-command-disabled")
                return@executes 0
            }
            when {
                crate.selective -> Editor.select(player, crate).let { 1 }
                Openings.tryOpen(player, crate, Openings.nearest(player, crate)) -> 1
                else -> 0
            }
        }.then(argument("amount", IntegerArgumentType.integer(1, 1000)).executes { context ->
            val player = player(context) ?: return@executes 0
            val crate = crate(context) ?: return@executes 0
            if (!crate.allowOpenCommand) {
                Messages.send(player, "crate.open-command-disabled")
                return@executes 0
            }
            if (Openings.massOpen(player, crate, IntegerArgumentType.getInteger(context, "amount"))) 1 else 0
        })))

        root.then(literal("preview").then(crateArg().executes { context ->
            val player = player(context) ?: return@executes 0
            Editor.preview(player, crate(context) ?: return@executes 0)
            1
        }.then(argument("players", EntityArgumentType.players()).requires(admin).executes { context ->
            val crate = crate(context) ?: return@executes 0
            EntityArgumentType.getPlayers(context, "players").onEach { Editor.preview(it, crate) }.size
        })))

        root.then(literal("virtualKeys").executes { context ->
            val player = player(context) ?: return@executes 0
            if (!KeyManager.isReady(player.uuid)) {
                Messages.send(player, "key.loading")
                return@executes 0
            }
            KeyBalanceScreenHandler.openOwn(player)
            1
        })

        // ---- editor ----
        root.then(literal("editor").requires(admin).executes { context ->
            Editor.main(player(context) ?: return@executes 0)
            1
        })
        root.then(literal("editCrate").requires(admin).then(crateArg().executes { context ->
            Editor.crate(player(context) ?: return@executes 0, crate(context) ?: return@executes 0)
            1
        }))
        root.then(literal("editKey").requires(admin).then(keyArg().executes { context ->
            Editor.key(player(context) ?: return@executes 0, key(context) ?: return@executes 0)
            1
        }))

        // ---- crates ----
        root.then(literal("createCrate").requires(admin).then(argument("id", StringArgumentType.word()).executes { context ->
            val created = Store.createCrate(StringArgumentType.getString(context, "id"))
            if (created == null) reply(context, "&cThat id is already in use.")
            else reply(context, "Created crate &f${created.identifier}&7 with a key of the same id. Edit it with /crates editCrate ${created.identifier}")
            if (created == null) 0 else 1
        }))

        root.then(literal("deleteCrate").requires(admin).then(crateArg().executes { context ->
            val crate = crate(context) ?: return@executes 0
            Store.delete(crate)
            reply(context, "Deleted crate &f${crate.identifier}&7 and every placed block of it.")
            1
        }))

        fun giveCrate(context: Context, players: Collection<ServerPlayerEntity>): Int {
            val crate = crate(context) ?: return 0
            for (player in players) {
                player.inventory.offerOrDrop(Keys.placer(crate))
                Messages.send(player, "crate.transformer.given", "crate_name" to crate.identifier, "player_name" to player.name.string)
            }
            return players.size
        }
        root.then(literal("giveCrate").requires(admin).then(crateArg().executes { context ->
            giveCrate(context, listOf(player(context) ?: return@executes 0))
        }.then(argument("players", EntityArgumentType.players()).executes { context ->
            giveCrate(context, EntityArgumentType.getPlayers(context, "players"))
        })))

        root.then(literal("placeCrate").requires(admin).then(crateArg().then(argument("pos", BlockPosArgumentType.blockPos()).executes { context ->
            val crate = crate(context) ?: return@executes 0
            val pos = BlockPosArgumentType.getBlockPos(context, "pos")
            val world = PebblesCrate.getWorldId(context.source.world)
            Store.place(WorldBlockPos(world, pos), crate)
            Messages.feedback(context.source, "crate.assigned", "crate_name" to crate.identifier, "position" to pos.toShortString(), "world" to world)
            1
        })))

        root.then(literal("removeCrate").requires(admin).then(argument("pos", BlockPosArgumentType.blockPos()).executes { context ->
            val pos = BlockPosArgumentType.getBlockPos(context, "pos")
            val world = PebblesCrate.getWorldId(context.source.world)
            if (!Store.unplace(WorldBlockPos(world, pos))) {
                reply(context, "&cThere is no crate at ${pos.toShortString()}.")
                return@executes 0
            }
            Messages.feedback(context.source, "crate.removed", "position" to pos.toShortString(), "world" to world)
            1
        }))

        root.then(literal("testOpen").requires(admin).then(crateArg().executes { context ->
            val player = player(context) ?: return@executes 0
            val crate = crate(context) ?: return@executes 0
            if (Openings.tryOpen(player, crate, Openings.nearest(player, crate), test = true)) 1 else 0
        }))

        fun simulate(context: Context, count: Int): Int {
            val crate = crate(context) ?: return 0
            val pool = Openings.rollable(null, crate)
            if (pool.isEmpty()) {
                Messages.sendError(context.source, "crate.no-prizes")
                return 0
            }
            val wins = HashMap<String, Int>()
            repeat(count) { Openings.roll(pool)?.let { wins.merge(it.identifier, 1, Int::plus) } }
            reply(context, "$count openings of &f${crate.identifier}&7 (rolled, configured):")
            for (reward in pool) {
                val rolled = (wins[reward.identifier] ?: 0) * 100.0 / count
                reply(context, "&f${reward.name()}&7: ${"%.2f".format(rolled)}%, ${"%.2f".format(Openings.chance(crate, reward))}%")
            }
            return count
        }
        root.then(literal("simulate").requires(admin).then(crateArg().executes { simulate(it, 1000) }
            .then(argument("count", IntegerArgumentType.integer(1, 1_000_000)).executes { simulate(it, IntegerArgumentType.getInteger(it, "count")) })))

        root.then(
            literal("giveReward").requires(admin).then(crateArg().then(argument("reward", StringArgumentType.word()).suggests { context, builder ->
                val rewards = Store.crates[StringArgumentType.getString(context, "crate")]?.rewards?.values.orEmpty()
                CommandSource.suggestMatching(rewards.map { it.identifier }, builder)
            }.then(argument("players", EntityArgumentType.players()).executes { context ->
                val crate = crate(context) ?: return@executes 0
                val id = StringArgumentType.getString(context, "reward")
                val reward = crate.rewards.values.firstOrNull { it.identifier == id }
                if (reward == null) {
                    reply(context, "&cCrate ${crate.identifier} has no reward with the id '$id'.")
                    return@executes 0
                }
                EntityArgumentType.getPlayers(context, "players").onEach { Openings.award(it, crate, reward) }.size
            })))
        )

        // ---- keys ----
        fun giveKey(context: Context, profiles: Collection<GameProfile>): Int {
            val key = key(context) ?: return 0
            val (given, queued) = giveKeys(context, key, profiles, amount(context))
            reply(context, "Gave ${amount(context)} &f${key.identifier}&7 key(s) to $given player(s)" + if (queued > 0) "; $queued more will get theirs when they join." else ".")
            return given + queued
        }
        root.then(literal("giveKey").requires(admin).then(keyArg().then(argument("players", GameProfileArgumentType.gameProfile()).executes { context ->
            giveKey(context, GameProfileArgumentType.getProfileArgument(context, "players"))
        }.then(amountArg().executes { context -> giveKey(context, GameProfileArgumentType.getProfileArgument(context, "players")) }))))

        fun everyone(context: Context) = context.source.server.playerManager.playerList.map { it.gameProfile }
        root.then(literal("giveKeyAll").requires(admin).then(keyArg().executes { context -> giveKey(context, everyone(context)) }
            .then(amountArg().executes { context -> giveKey(context, everyone(context)) })))

        fun takeKey(context: Context): Int {
            val key = key(context) ?: return 0
            var taken = 0
            for (player in EntityArgumentType.getPlayers(context, "players")) taken += Keys.take(player, key, amount(context))
            reply(context, "Took $taken &f${key.identifier}&7 key(s).")
            return taken
        }
        root.then(literal("takeKey").requires(admin).then(keyArg().then(argument("players", EntityArgumentType.players()).executes { takeKey(it) }
            .then(amountArg().executes { takeKey(it) }))))

        root.then(literal("checkKeys").requires(admin).then(argument("player", EntityArgumentType.player()).executes { context ->
            val target = EntityArgumentType.getPlayer(context, "player")
            val held = Store.keys.values.map { it to Keys.count(target, it) }.filter { it.second > 0 }
            reply(context, "${target.name.string} holds: " + held.joinToString { "&f${it.second} ${it.first.identifier}&7" }.ifEmpty { "no keys" })
            1
        }))

        // Turns key items into wallet balance, for keys that were switched to virtual after being handed out.
        root.then(literal("convertKeys").requires(admin).then(argument("players", EntityArgumentType.players()).executes { context ->
            var converted = 0
            for (player in EntityArgumentType.getPlayers(context, "players")) {
                if (!KeyManager.isReady(player.uuid)) {
                    Messages.sendError(context.source, "command.keys-loading", "player_name" to player.name.string)
                    continue
                }
                for (slot in 0 until player.inventory.size()) {
                    val stack = player.inventory.getStack(slot)
                    val key = Keys.keyOf(stack)?.takeIf { KeyManager.isVirtual(it) } ?: continue
                    // Credited before the item is removed: a failed write must not eat the key.
                    if (!KeyManager.add(player.uuid, key.identifier, stack.count)) continue
                    converted += stack.count
                    player.inventory.setStack(slot, ItemStack.EMPTY)
                }
            }
            reply(context, "Converted $converted key item(s) into wallet balance.")
            converted
        }))

        // ---- progress ----
        root.then(literal("history").requires(admin).then(argument("name", StringArgumentType.word()).executes { history(it, 10) }
            .then(argument("count", IntegerArgumentType.integer(1, 100)).executes { history(it, IntegerArgumentType.getInteger(it, "count")) })))

        fun resetOpenings(context: Context, crate: String?): Int {
            val profiles = GameProfileArgumentType.getProfileArgument(context, "players")
            profiles.forEach { Progress.resetOpenings(it.id, crate) }
            reply(context, "Reset the opening count of ${profiles.size} player(s)" + if (crate == null) "." else " for &f$crate&7.")
            return profiles.size
        }
        root.then(literal("resetOpenings").requires(admin).then(argument("players", GameProfileArgumentType.gameProfile()).executes { resetOpenings(it, null) }
            .then(crateArg().executes { context -> resetOpenings(context, crate(context)?.identifier ?: return@executes 0) })))

        fun rewardArg() = argument("reward", StringArgumentType.word()).suggests { context, builder ->
            val rewards = Store.crates[StringArgumentType.getString(context, "crate")]?.rewards?.values.orEmpty()
            CommandSource.suggestMatching(rewards.map { it.identifier }, builder)
        }
        root.then(literal("resetGlobalWinLimit").requires(admin).then(crateArg().then(rewardArg().executes { context ->
            val crate = crate(context) ?: return@executes 0
            Progress.resetGlobalWins(crate.identifier, StringArgumentType.getString(context, "reward"))
            reply(context, "Reset the server-wide win count.")
            1
        })))
        root.then(
            literal("resetPlayerWinLimit").requires(admin).then(crateArg().then(rewardArg().then(argument("players", GameProfileArgumentType.gameProfile()).executes { context ->
                val crate = crate(context) ?: return@executes 0
                val profiles = GameProfileArgumentType.getProfileArgument(context, "players")
                profiles.forEach { Progress.resetPlayerWins(it.id, crate.identifier, StringArgumentType.getString(context, "reward")) }
                reply(context, "Reset the win count of ${profiles.size} player(s).")
                profiles.size
            })))
        )

        // ---- general ----
        fun migrate(context: Context, apply: Boolean): Int {
            val lines = Store.migrate(apply)
            if (lines.isEmpty()) {
                reply(context, "Nothing is in the old format.")
                return 0
            }
            reply(context, if (apply) "&aMigrated. The original files are under config/pebbles-crate/backups/." else "This is what migrating would do. Run &f/crates migrate confirm&7 to do it:")
            lines.forEach { reply(context, "&f- $it") }
            return lines.size
        }
        root.then(literal("migrate").requires(admin).executes { migrate(it, false) }.then(literal("confirm").executes { migrate(it, true) }))

        root.then(literal("reload").requires(admin).executes { context ->
            PebblesCrate.reloadConfigs()
            Messages.feedback(context.source, "command.reloaded")
            1
        })

        val node = dispatcher.register(root)
        dispatcher.register(literal("crate").redirect(node))
        dispatcher.register(literal("pcrates").redirect(node))

        dispatcher.register(
            literal("padmin").requires(admin).then(literal("reload").executes { context ->
                PebblesCrate.reloadConfigs()
                Messages.feedback(context.source, "command.reloaded")
                1
            }).then(
                literal("givekey").then(
                    argument("players", GameProfileArgumentType.gameProfile()).then(
                        amountArg().then(argument("crateName", StringArgumentType.greedyString()).suggests { _, builder ->
                            CommandSource.suggestMatching(Store.crates.keys, builder)
                        }.executes { context ->
                            val name = StringArgumentType.getString(context, "crateName")
                            val key = Store.crateByName(name)?.linkedKeysIds?.firstNotNullOfOrNull { Store.keys[it] }
                            if (key == null) {
                                Messages.sendError(context.source, "command.crate-unknown", "crate_name" to name)
                                return@executes 0
                            }
                            val (given, queued) = giveKeys(context, key, GameProfileArgumentType.getProfileArgument(context, "players"), amount(context))
                            given + queued
                        })
                    )
                )
            )
        )
    }
}
