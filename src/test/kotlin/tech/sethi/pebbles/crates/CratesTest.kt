package tech.sethi.pebbles.crates

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.StringReader
import net.minecraft.Bootstrap
import net.minecraft.SharedConstants
import net.minecraft.command.argument.ItemStringReader
import net.minecraft.component.type.NbtComponent
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.nbt.NbtCompound
import net.minecraft.nbt.NbtOps
import net.minecraft.registry.BuiltinRegistries
import net.minecraft.server.command.ServerCommandSource
import net.minecraft.text.Text
import tech.sethi.pebbles.crates.commands.CrateCommand
import tech.sethi.pebbles.crates.config.EditorLang
import tech.sethi.pebbles.crates.data.Progress
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Key
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.ItemSpec
import tech.sethi.pebbles.crates.model.Rarity
import tech.sethi.pebbles.crates.model.Reward
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.opening.Openings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.util.UUID

class CratesTest {
    private val root = File("config/pebbles-crate")

    /** An old-format crate keeps working as read, and migrating rewrites it without losing anything. */
    @Test
    fun legacyCrateIsConvertedAndMigrated() {
        root.deleteRecursively()
        File(root, "crates").mkdirs()
        File(root, "crates/Vote Crate.json").writeText(
            """
            {
              "crateName": "Vote Crate",
              "screenName": "&6Vote",
              "crateKey": { "material": "minecraft:tripwire_hook", "name": "&eVote Key", "lore": ["&7Opens a Vote Crate"] },
              "style": { "particleStyle": "heart", "animationSteps": 14, "finalScale": 2.0 },
              "prize": [
                { "name": "&bDiamond", "material": "minecraft:diamond", "amount": 3, "chance": 40,
                  "commands": ["give {player_name} minecraft:diamond 3"],
                  "broadcast": "&6{player_name} &fgot {prize_name}", "lore": ["{chance}%"] },
                { "name": "Elytra", "material": "minecraft:elytra", "amount": 1, "chance": 5, "commands": [] }
              ]
            }
            """.trimIndent()
        )
        // One entry in each key format the old file ever had, one of them with a style of its own
        File(root, "crate_data.json").writeText(
            """{ "2199023222900": "Vote Crate", "minecraft:the_nether:-137713829994433": { "name": "Vote Crate", "style": { "finalScale": 3.0 } } }"""
        )

        Store.reload()

        val crate = Store.crates["vote_crate"]!!
        assertEquals("&6Vote", crate.displayName)
        assertEquals(listOf("Vote Crate"), crate.legacyNames)
        assertEquals(2, crate.rewards.size)
        assertEquals("heart", crate.idleEffects.style)
        assertEquals(2.0, crate.openingAnimation.displayScale)
        assertEquals("VOTE_CRATE_ROLL", crate.openingAnimation.open)
        assertEquals(14, Store.animation("vote_crate_roll")!!.timing.spinSteps)
        assertFalse(crate.hologram.enabled)

        val diamond = crate.rewards.values.first()
        assertEquals(40.0, diamond.weight)
        assertEquals(listOf("give {player_name} minecraft:diamond 3"), diamond.winCommands)
        assertTrue(diamond.broadcast)
        assertFalse(diamond.allowWinMessage)

        assertEquals("&eVote Key", Store.keys["vote_crate"]!!.displayName)
        assertEquals(listOf("vote_crate", "vote_crate"), Store.locations.values.toList())
        assertEquals(crate, Store.crateByName("Vote Crate"))

        // A preview changes nothing on disk
        assertTrue(Store.pendingMigration)
        assertTrue(Store.migrate(false).isNotEmpty())
        assertTrue(File(root, "crates/Vote Crate.json").exists())
        assertFalse(File(root, "crates/vote_crate.json").exists())

        Store.migrate(true)
        assertFalse(File(root, "crates/Vote Crate.json").exists())
        assertFalse(File(root, "crate_data.json").exists())
        assertTrue(File(root, "keys/vote_crate.json").exists())
        assertTrue(File(root, "animations/vote_crate_roll.json").exists())
        assertTrue(File(root, "locations.json").exists())
        val backups = File(root, "backups").walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertEquals(setOf("Vote Crate.json", "crate_data.json"), backups)

        val written = File(root, "crates/vote_crate.json").readText()
        for (key in listOf("\"display-name\"", "\"linked-keys-ids\"", "\"win-commands\"", "\"opening-animation\"", "\"pre-open\"")) {
            assertTrue(key in written, "$key missing from the written crate file")
        }

        // What was written reads back as the same crate, and nothing is left to migrate
        Store.reload()
        assertFalse(Store.pendingMigration)
        val reread = Store.crates["vote_crate"]!!
        assertEquals(written, Store.gson.toJson(reread))
        assertEquals(2, Store.locations.size)
        assertEquals("VOTE_CRATE_ROLL", reread.openingAnimation.open)
    }

    @Test
    fun rollFollowsWeightsAndSkipsWhatCannotBeWon() {
        val crate = Crate(identifier = "test")
        crate.addReward(Reward(identifier = "common", weight = 75.0))
        crate.addReward(Reward(identifier = "rare", weight = 25.0))
        crate.addReward(Reward(identifier = "zero", weight = 0.0))
        crate.addReward(Reward(identifier = "off", weight = 500.0, enabled = false))

        val pool = Openings.rollable(null, crate)
        assertEquals(listOf("common", "rare"), pool.map { it.identifier })
        assertEquals(75.0, Openings.chance(crate, pool[0]))
        assertEquals(0.0, Openings.chance(crate, crate.rewards.values.last()))

        val wins = HashMap<String, Int>()
        repeat(20_000) { wins.merge(Openings.roll(pool)!!.identifier, 1, Int::plus) }
        assertEquals(setOf("common", "rare"), wins.keys)
        assertTrue(wins.getValue("common") in 14_400..15_600, "common won ${wins["common"]} of 20000")

        assertEquals(null, Openings.roll(emptyList()))
    }

    /** Win limits, guaranteed rewards and rarities all change what a roll can land on. */
    @Test
    fun limitsGuaranteesAndRaritiesShapeTheRoll() {
        File(root, "playerdata").deleteRecursively()
        File(root, "logs").deleteRecursively()
        Progress.load()

        fun reward(id: String, weight: Double = 1.0) = Reward(identifier = id, displayItem = ItemSpec(displayName = id), weight = weight)
        val player = UUID.randomUUID()
        val crate = Crate(identifier = "limits")
        val once = reward("once").apply { winLimits = 1 }
        val filler = reward("filler")
        val pity = reward("pity", 0.001).apply { guaranteedWin = 3 }
        val scarce = reward("scarce").apply { globalWinLimit = 1 }
        listOf(once, filler, pity, scarce).forEach { crate.addReward(it) }

        // A per-player limit closes the reward to that player only
        assertTrue(Progress.available(player, crate, once))
        Progress.record(player, "Tester", crate, once)
        assertFalse(Progress.available(player, crate, once))
        assertTrue(Progress.available(UUID.randomUUID(), crate, once))

        // Two openings without the guaranteed reward make it certain on the third
        assertEquals(null, Progress.guaranteed(player, crate, listOf(filler, pity)))
        Progress.record(player, "Tester", crate, filler)
        assertEquals(pity, Progress.guaranteed(player, crate, listOf(filler, pity)))
        Progress.record(player, "Tester", crate, pity)
        assertEquals(null, Progress.guaranteed(player, crate, listOf(filler, pity)))

        // A server-wide limit closes the reward to everyone, and to the roll
        Progress.record(UUID.randomUUID(), "Other", crate, scarce)
        assertFalse(Progress.available(player, crate, scarce))
        assertFalse(scarce in Openings.rollable(null, crate))
        assertEquals(0.0, Openings.chance(crate, scarce))

        assertEquals(3, Progress.openings(player, "limits"))
        assertEquals(3, Progress.totalOpenings(player))
        assertEquals(3, Progress.history("tester", 10).size)
        assertTrue(Progress.history("tester", 1).single().endsWith("limits: pity"))

        // A tier weighs what its rarity says, however many rewards share it
        Store.rarities["common"] = Rarity("common", "Common", 90.0)
        Store.rarities["legendary"] = Rarity("legendary", "Legendary", 10.0)
        val tiers = listOf(
            reward("c1", 1.0).apply { rarity = "common" },
            reward("c2", 3.0).apply { rarity = "common" },
            reward("l", 50.0).apply { rarity = "legendary" },
            reward("plain", 7.0),
        )
        assertEquals(listOf(22.5, 67.5, 10.0, 7.0), Openings.weights(tiers))
    }

    /** A key is taken at the start of an opening and the reward given at the end; a crash between must not lose it. */
    @Test
    fun anOpeningCutShortByACrashIsOwedOnRestart() {
        File(root, "playerdata").deleteRecursively()
        Progress.load()
        val crate = Crate(identifier = "crash")
        val prize = Reward(identifier = "prize", displayItem = ItemSpec(displayName = "Prize"))
        val progress = File(root, "playerdata/progress.json")

        // Finished normally: nothing is owed after a restart
        val finished = UUID.randomUUID()
        Progress.begin(finished, crate, prize)
        Progress.done(finished)
        Progress.load()
        assertFalse(progress.exists() && finished.toString() in progress.readText())

        // Never finished: the restart finds it in the journal and queues it for the player
        val interrupted = UUID.randomUUID()
        Progress.begin(interrupted, crate, prize)
        Progress.load()
        val written = progress.readText()
        assertTrue(interrupted.toString() in written && "\"pending-rewards\"" in written && "\"prize\"" in written, written)
        assertFalse(interrupted.toString() in File(root, "playerdata/in-flight.json").readText())

        // Keys for an offline player are on disk the moment they are granted
        val offline = UUID.randomUUID()
        Progress.queueKeys(offline, "Away", "vote", 3)
        Progress.queueKeys(offline, "Away", "vote", 2)
        assertTrue(Regex("\"vote\":\\s*5").containsMatchIn(progress.readText()))
    }

    /** Keys the original mod handed out carry the crate's name, and its configs often left the namespace off materials. */
    @Test
    fun keysFromTheOriginalModStillOpenTheirCrate() {
        bootstrap()
        val key = Key(identifier = "vote_crate", item = ItemSpec("tripwire_hook"), legacyNames = mutableListOf("Vote Crate"))
        Store.keys[key.identifier] = key

        fun oldKey(item: Item, crateName: String) = ItemStack(item).apply {
            set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(NbtCompound().apply { putString("CrateName", crateName) }))
        }
        assertEquals(key, Keys.keyOf(oldKey(Items.TRIPWIRE_HOOK, "Vote Crate")))
        // The same name on another item is the old placer paper, not a key
        assertEquals(null, Keys.keyOf(oldKey(Items.PAPER, "Vote Crate")))
        assertEquals(null, Keys.keyOf(oldKey(Items.TRIPWIRE_HOOK, "Some Other Crate")))
        assertEquals(null, Keys.keyOf(ItemStack(Items.TRIPWIRE_HOOK)))
    }

    private fun bootstrap() {
        SharedConstants.createGameVersion()
        Bootstrap.initialize()
    }

    /** Brigadier only reports a malformed tree when it is built, which is otherwise at server start. */
    @Test
    fun commandTreeBuilds() {
        bootstrap()
        val dispatcher = CommandDispatcher<ServerCommandSource>()
        CrateCommand.register(dispatcher)

        val crates = dispatcher.root.getChild("crates")
        for (name in listOf("editor", "open", "preview", "giveKey", "placeCrate", "simulate", "migrate", "reload")) {
            assertTrue(crates.getChild(name) != null, "/crates $name is missing")
        }
        assertEquals(crates, dispatcher.root.getChild("crate").redirect)
        // The form vote listeners already run on live servers
        assertTrue(dispatcher.root.getChild("padmin").getChild("givekey") != null)
    }

    /** The give command written for an item added in game has to hand back exactly that item. */
    @Test
    fun giveCommandRebuildsTheItem() {
        bootstrap()
        val registries = BuiltinRegistries.createWrapperLookup()
        PebblesCrate.nbtOps = registries.getOps(NbtOps.INSTANCE)

        val sword = ItemStack(Items.DIAMOND_SWORD)
        sword.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Blade's \"Edge\", [mk=2]"))
        sword.set(DataComponentTypes.LORE, LoreComponent(listOf(Text.literal("line one"), Text.literal("line, two"))))
        sword.set(DataComponentTypes.MAX_DAMAGE, 9000)
        sword.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        sword.remove(DataComponentTypes.RARITY)

        val command = ItemSpec.giveCommand(sword.copyWithCount(1))
        assertTrue(command.startsWith("give %player% minecraft:diamond_sword["), command)
        assertTrue(command.endsWith(" 1"), command)

        val parsed = ItemStringReader(registries).consume(StringReader(command.removePrefix("give %player% ").removeSuffix(" 1")))
        val given = ItemStack(parsed.item(), 1, parsed.components())
        assertTrue(ItemStack.areItemsAndComponentsEqual(sword, given), "the give command produced a different item: $command")

        // The same item kept as a display item comes back identical too
        assertTrue(ItemStack.areItemsAndComponentsEqual(sword, ItemSpec.of(sword).toStack()))

        // A plain item needs no component list at all
        assertEquals("give %player% minecraft:diamond 16", ItemSpec.giveCommand(ItemStack(Items.DIAMOND, 16)))
    }

    /** editor.json translates the editor by its English text, and a reload keeps what the admin wrote. */
    @Test
    fun editorTextIsTranslatedFromEditorJson() {
        val file = File(root, "editor.json")
        root.mkdirs()
        file.writeText("""{ "&8Crate: {0}": "&8Caja: {0}" }""")
        EditorLang.reload()

        assertEquals("&8Caja: vote", EditorLang.t("&8Crate: {0}", "vote"))
        // A line the file does not have stays English
        assertEquals("No such line 7 of 9", EditorLang.t("No such line {0} of {1}", 7, 9))

        val written = file.readText()
        assertTrue("\"&8Crate: {0}\": \"&8Caja: {0}\"" in written, written)
        // The build's list of editor lines tops the file up for the admin to translate
        assertTrue("\"&8Crates Editor\": \"&8Crates Editor\"" in written, written)
    }
}
