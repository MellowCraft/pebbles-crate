package tech.sethi.pebbles.crates.gui

import net.minecraft.component.DataComponentTypes
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import tech.sethi.pebbles.crates.config.Messages
import tech.sethi.pebbles.crates.config.ParticleStyle
import tech.sethi.pebbles.crates.config.t
import tech.sethi.pebbles.crates.data.Progress
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.ItemSpec
import tech.sethi.pebbles.crates.model.Key
import tech.sethi.pebbles.crates.model.Rarity
import tech.sethi.pebbles.crates.model.Reward
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.model.fillPlaceholders
import tech.sethi.pebbles.crates.opening.Openings
import tech.sethi.pebbles.crates.util.WorldBlockPos
import tech.sethi.pebbles.crates.util.styledText

/**
 * `/crates editor`: every screen an admin edits crates, keys and animations through.
 *
 * Each screen edits the live objects in [Store] and saves on every change, so the JSON on disk is
 * never behind what the screen shows and nothing needs a reload. The files stay the source of
 * truth - whatever is edited by hand is what these screens show after `/crates reload`.
 */
object Editor {
    private val CLICKS = listOf("LEFT", "RIGHT", "BOTH", "NONE")
    private val BILLBOARDS = listOf("CENTER", "VERTICAL", "HORIZONTAL", "FIXED")

    fun say(player: ServerPlayerEntity, text: String) = player.sendMessage(styledText("&6[Crates] &7$text"), false)

    private fun itemOf(id: String): ItemStack =
        ItemStack(Identifier.tryParse(id)?.let { Registries.ITEM.get(it) }?.takeIf { it != Items.AIR } ?: Items.BARRIER)

    /** Text shown exactly as written, colour codes and all - what an admin needs when editing it. */
    private fun raw(stack: ItemStack, text: String): ItemStack =
        stack.apply { set(DataComponentTypes.CUSTOM_NAME, Text.literal(text.ifEmpty { t("(blank line)") })) }

    fun main(p: ServerPlayerEntity) {
        Menu(p, t("&8Crates Editor"), 3) {
            button(10, icon(Items.CHEST, t("&eCrates"), t("&7{0} crate(s)", Store.crates.size))) { crates(p) }
            button(12, icon(Items.TRIPWIRE_HOOK, t("&eKeys"), t("&7{0} key(s)", Store.keys.size))) { keys(p) }
            button(14, icon(Items.ENDER_EYE, t("&eAnimations"), t("&7{0} opening animation(s)", Store.animations.size))) { animations(p) }
            button(
                16, icon(
                    Items.HOPPER, t("&eMigrations"),
                    if (Store.pendingMigration) t("&c{0} old-format crate file(s) waiting", Store.legacy.size) else t("&7Nothing to migrate")
                )
            ) { migrations(p) }
            button(22, icon(Items.NETHER_STAR, t("&eRarities"), t("&7{0} tier(s), in rarities.json", Store.rarities.size))) { rarities(p) }
        }.open()
    }

    // ---- crates --------------------------------------------------------------------------------

    fun crates(p: ServerPlayerEntity, page: Int = 0) {
        Menu(p, t("&8Crates"), 6) {
            page(Store.crates.values.toList(), page, { crates(p, it) }) { slot, c ->
                val lore = mutableListOf(
                    t("&7Id: &f{0}", c.identifier),
                    t("&7Rewards: &f{0}", c.rewards.size),
                    t("&7Placed: &f{0}", Store.locations.values.count { it == c.identifier })
                )
                if (c.identifier in Store.legacy) lore += t("&cOld-format file: rewritten on its first edit")
                button(slot, icon(Items.CHEST, c.displayName, *lore.toTypedArray(), "", t("&8Left edit  Right get the placer"))) { click ->
                    if (click == Click.RIGHT) p.giveItemStack(Keys.placer(c)) else crate(p, c)
                }
            }
            back(45) { main(p) }
            button(49, icon(Items.LIME_STAINED_GLASS_PANE, t("&aCreate a crate"), t("&7Asks for its id in chat"))) {
                Prompts.ask(p, t("Type the new crate's id")) { answer ->
                    val created = answer?.let { Store.createCrate(it) }
                    if (answer != null && created == null) say(p, t("&cThat id is already in use."))
                    if (created != null) crate(p, created) else crates(p, page)
                }
            }
        }.open()
    }

    fun crate(p: ServerPlayerEntity, c: Crate) {
        Menu(p, t("&8Crate: {0}", c.identifier), 6) {
            onChange = { Store.save(c) }
            val animation = c.openingAnimation

            button(4, icon(Items.CHEST, c.displayName, t("&7Id: &f{0}", c.identifier), t("&7File: &fcrates/{0}.json", c.identifier)))

            text(10, Items.NAME_TAG, t("Display Name"), c.displayName) { c.displayName = it }
            toggle(11, Items.LEVER, t("Enabled"), c.enabled) { c.enabled = it }
            button(12, icon(Items.DIAMOND, t("&eRewards"), t("&7{0} reward(s)", c.rewards.size), "", t("&8Click to edit"))) { rewards(p, c) }
            button(
                13, icon(
                    Items.ENDER_EYE, t("&eOpening Animations"), t("&7Pre open: &f{0}", animation.preOpen), t("&7Open: &f{0}", animation.open),
                    t("&7Reward display: &f{0}", animation.display), "", t("&8Click to edit")
                )
            ) { crateAnimations(p, c) }
            button(
                14, icon(
                    Items.ARMOR_STAND, t("&eHologram"), t("&7{0}&7, {1} line(s)", if (c.hologram.enabled) t("&aon") else t("&coff"), c.hologram.lines.size),
                    "", t("&8Click to edit")
                )
            ) { hologram(p, c) }
            button(
                15, icon(Items.TRIPWIRE_HOOK, t("&eLinked Keys"), "&7${c.linkedKeysIds.joinToString().ifEmpty { t("none") }}", "", t("&8Click to edit"))
            ) { linkKeys(p, c) }
            cycle(16, Items.BLAZE_POWDER, t("Idle Effect"), c.idleEffects.style, ParticleStyle.ids) { c.idleEffects.style = it }

            toggle(19, Items.TRIPWIRE_HOOK, t("Key Required"), c.keyRequired) { c.keyRequired = it }
            number(20, Items.IRON_NUGGET, t("Keys Per Opening"), c.keysPerOpening.toDouble(), 1.0, 1.0, 64.0) { c.keysPerOpening = it.toInt() }
            toggle(
                21, Items.PLAYER_HEAD, t("Simultaneous Openings"), c.simultaneousOpenings, t("&7On: everyone can open at once and"),
                t("&7sees only their own animation."), t("&7Off: one opener at a time, and"), t("&7players nearby watch.")
            ) { c.simultaneousOpenings = it }
            number(22, Items.CLOCK, t("Open Cooldown"), c.openCooldown.toDouble(), 1.0, 0.0, 86400.0, t("&7Seconds, per player")) {
                c.openCooldown = it.toInt()
            }
            toggle(23, Items.IRON_DOOR, t("Permission Required"), c.permission.required) { c.permission.required = it }
            text(
                24, Items.OAK_SIGN, t("Permission Node"), c.permission.permission.ifBlank { "pebbles.crate.${c.identifier}" }
            ) { c.permission.permission = it }
            text(25, Items.GLOWSTONE_DUST, t("Idle Particle"), c.idleEffects.particle, t("&7A particle id; - for the style's own")) {
                c.idleEffects.particle = it.takeUnless { value -> value == "-" }
            }

            cycle(28, Items.STONE_BUTTON, t("Open Click"), c.clicks.open, CLICKS) { c.clicks.open = it }
            cycle(29, Items.OAK_BUTTON, t("Preview Click"), c.clicks.preview, CLICKS) { c.clicks.preview = it }
            toggle(30, Items.COMMAND_BLOCK, t("Allow Open Command"), c.allowOpenCommand, "&7/crates open ${c.identifier}") {
                c.allowOpenCommand = it
            }
            text(
                31, Items.BELL, t("Broadcast Message"), c.broadcast.message, t("&7For rewards with broadcast on."), "&7%player% %reward% %crate%"
            ) { c.broadcast.message = it }
            button(32, icon(Items.ENDER_PEARL, t("&eTest Opening"), t("&7Plays the animations for you."), t("&7No key taken, nothing given."))) {
                p.closeHandledScreen()
                Openings.tryOpen(p, c, Openings.nearest(p, c), test = true)
            }
            button(33, icon(Items.SPYGLASS, t("&ePreview"), t("&7What players see"))) { preview(p, c) }
            button(34, icon(Items.PAPER, t("&eGet the Placer"), t("&7Right-click a block with it"), t("&7to make that block this crate."))) {
                p.giveItemStack(Keys.placer(c))
            }

            toggle(38, Items.ITEM_FRAME, t("Preview Item"), c.previewItem, t("&7A reward cycling above the block."), t("&7Lifts the hologram to make room.")) {
                c.previewItem = it
            }
            cycle(
                39, Items.COMPARATOR, t("Rewards Mode"), c.rewardsMode, listOf("RANDOM", "SELECTIVE"), t("&7RANDOM rolls a reward."),
                t("&7SELECTIVE lets the player pick one"), t("&7for its Required Keys.")
            ) { c.rewardsMode = it }
            button(
                40, icon(Items.GOLD_INGOT, t("&eOpen Cost"), t("&7Now: &f{0}", if (c.openCost.active) Openings.costText(c.openCost) else t("none")), "", t("&8Click to edit"))
            ) { openCost(p, c) }
            toggle(41, Items.HOPPER, t("Mass Opening"), c.massOpening.enabled, t("&7Sneak-click the crate, or"), t("&7/crates open {0} <amount>", c.identifier)) {
                c.massOpening.enabled = it
            }
            number(42, Items.CHEST, t("Mass Opening Limit"), c.massOpening.maxAmount.toDouble(), 1.0, 1.0, 1000.0, t("&7The most one batch may open")) {
                c.massOpening.maxAmount = it.toInt()
            }

            button(37, icon(Items.SLIME_BALL, t("&eClone Crate"), t("&7Asks for the copy's id in chat"))) {
                Prompts.ask(p, t("Type the id for the copy of {0}", c.identifier)) { answer ->
                    val copy = answer?.let { Store.cloneCrate(c, it) }
                    if (answer != null && copy == null) say(p, t("&cThat id is already in use."))
                    crate(p, copy ?: c)
                }
            }
            button(43, icon(Items.BARRIER, t("&cDelete Crate"), t("&7Removes the file and every"), t("&7placed block of this crate."), "", t("&8Shift-click to delete"))) { click ->
                if (click == Click.SHIFT_LEFT || click == Click.SHIFT_RIGHT) {
                    Store.delete(c)
                    crates(p)
                }
            }
            back(45) { crates(p) }
        }.open()
    }

    fun openCost(p: ServerPlayerEntity, c: Crate) {
        Menu(p, t("&8Open cost: {0}", c.identifier), 3) {
            onChange = { Store.save(c) }
            val cost = c.openCost
            cycle(
                11, Items.GOLD_INGOT, t("Engine"), cost.engine, listOf("NONE", "XP_LEVELS", "ECONOMY"), t("&7ECONOMY needs an economy mod that"),
                t("&7supports the Common Economy API.")
            ) { cost.engine = it }
            number(12, Items.GOLD_NUGGET, t("Amount"), cost.amount, 1.0, 0.0, 1_000_000_000.0) { cost.amount = it }
            text(13, Items.OAK_SIGN, t("Currency"), cost.currency.ifBlank { null }, t("&7An economy currency id;"), t("&7- for the server's first")) {
                cost.currency = if (it == "-") "" else it
            }
            toggle(
                14, Items.TRIPWIRE_HOOK, t("Key Skips Cost"), cost.keySkipsCost, t("&7On: a key opens it for free, and"), t("&7without one the cost does."),
                t("&7Off: both are needed.")
            ) { cost.keySkipsCost = it }
            back(22) { crate(p, c) }
        }.open()
    }

    fun hologram(p: ServerPlayerEntity, c: Crate) {
        Menu(p, t("&8Hologram: {0}", c.identifier), 3) {
            onChange = { Store.save(c) }
            val h = c.hologram
            toggle(10, Items.LEVER, t("Enabled"), h.enabled) { h.enabled = it }
            button(
                11, icon(
                    Items.WRITABLE_BOOK, t("&eLines"), *h.lines.map { "&f$it" }.toTypedArray(), "", "&7%name% %player% %keys%",
                    "&7%cooldown% %online% %max_online%", "", t("&8Click to edit")
                )
            ) { lines(p, t("Hologram lines"), h.lines, { Store.save(c) }) { hologram(p, c) } }
            number(12, Items.LADDER, t("Offset"), h.offset, 0.1, -5.0, 10.0, t("&7Blocks above the usual height")) { h.offset = it }
            number(13, Items.STRING, t("Line Gap"), h.lineGap, 0.05, 0.05, 2.0) { h.lineGap = it }
            number(14, Items.SLIME_BALL, t("Scale"), h.scale, 0.1, 0.1, 10.0) { h.scale = it }
            cycle(15, Items.COMPASS, t("Billboard"), h.billboard, BILLBOARDS) { h.billboard = it }
            text(16, Items.BLACK_DYE, t("Background"), h.background, t("&7#AARRGGBB, #RRGGBB or A,R,G,B")) { h.background = it }
            number(19, Items.GLASS, t("Text Opacity"), h.textOpacity.toDouble(), 5.0, 0.0, 255.0) { h.textOpacity = it.toInt() }
            toggle(20, Items.GLASS_PANE, t("See Through"), h.seeThrough, t("&7Visible through blocks")) { h.seeThrough = it }
            toggle(21, Items.INK_SAC, t("Text Shadow"), h.textShadow) { h.textShadow = it }
            back(22) { crate(p, c) }
        }.open()
    }

    fun crateAnimations(p: ServerPlayerEntity, c: Crate) {
        Menu(p, t("&8Animations: {0}", c.identifier), 3) {
            onChange = { Store.save(c) }
            val a = c.openingAnimation
            val file = Store.animation(a.open)

            cycle(10, Items.FLINT_AND_STEEL, t("Pre Open"), a.preOpen, Openings.PRE_OPEN, t("&7An effect at the crate before it opens")) { a.preOpen = it }
            cycle(
                12, Items.ENDER_EYE, t("Open"), a.open, Store.animations.keys.toList(), "&7${file?.name ?: t("&cNo such animation")}",
                t("&7Type: &f{0}", file?.type ?: "-"), "&8${file?.description.orEmpty()}"
            ) { a.open = it }
            button(13, icon(Items.WRITABLE_BOOK, t("&eEdit {0}", a.open), t("&7Slots, timing and sounds of"), t("&7the animation chosen on the left."))) {
                if (file != null) animation(p, a.open) { crateAnimations(p, c) }
            }
            cycle(14, Items.FIREWORK_ROCKET, t("Reward Display"), a.display, Openings.DISPLAYS.keys.toList(), t("&7The prize shown above the crate")) {
                a.display = it
            }
            number(15, Items.CLOCK, t("Display Ticks"), a.displayTicks.toDouble(), 5.0, 0.0, 600.0, t("&720 ticks = 1 second")) { a.displayTicks = it.toInt() }
            number(16, Items.SLIME_BALL, t("Display Scale"), a.displayScale, 0.25, 0.25, 10.0) { a.displayScale = it }
            text(19, Items.GLOWSTONE_DUST, t("Display Particle"), a.displayParticle, t("&7A particle id; - for the display's own")) {
                a.displayParticle = it.takeUnless { value -> value == "-" }
            }
            button(22, icon(Items.ENDER_PEARL, t("&eTest Opening"), t("&7No key taken, nothing given."))) {
                p.closeHandledScreen()
                Openings.tryOpen(p, c, Openings.nearest(p, c), test = true)
            }
            back(26) { crate(p, c) }
        }.open()
    }

    fun linkKeys(p: ServerPlayerEntity, c: Crate, page: Int = 0) {
        Menu(p, t("&8Linked keys: {0}", c.identifier), 6) {
            page(Store.keys.values.toList(), page, { linkKeys(p, c, it) }) { slot, key ->
                val linked = key.identifier in c.linkedKeysIds
                button(
                    slot, icon(Keys.stack(key), null, t("&7Id: &f{0}", key.identifier), if (linked) t("&aOpens this crate") else t("&8Not linked"), "", t("&8Click to toggle"))
                ) {
                    if (linked) c.linkedKeysIds.remove(key.identifier) else c.linkedKeysIds.add(key.identifier)
                    Store.save(c)
                    refresh()
                }
            }
            back(45) { crate(p, c) }
        }.open()
    }

    // ---- rewards -------------------------------------------------------------------------------

    fun rewards(p: ServerPlayerEntity, c: Crate, page: Int = 0) {
        Menu(p, t("&8Rewards: {0}", c.identifier), 6) {
            page(c.rewards.entries.toList(), page, { rewards(p, c, it) }) { slot, (key, r) ->
                val lore = mutableListOf(
                    "", t("&7Weight: &f{0} &8({1}%)", r.weight, "%.2f".format(Openings.chance(c, r))), t("&7Commands: &f{0}", r.winCommands.size)
                )
                if (!r.enabled) lore += t("&cDisabled")
                button(slot, icon(r.icon(), null, *lore.toTypedArray(), "", t("&8Left edit  Shift-right delete"))) { click ->
                    if (click == Click.SHIFT_RIGHT) {
                        c.rewards.remove(key)
                        Store.save(c)
                        refresh()
                    } else reward(p, c, r)
                }
            }
            back(45) { crate(p, c) }
            button(
                49, icon(
                    Items.HOPPER, t("&aAdd a reward"), t("&7Click an item in your inventory:"), t("&7it becomes a reward that gives"),
                    t("&7exactly that item, through a give"), t("&7command written to the crate file."), "",
                    t("&8Click here instead for an empty,"), t("&8command-only reward.")
                )
            ) {
                c.addReward(Reward(displayItem = ItemSpec("minecraft:paper", displayName = t("&fNew reward"))))
                Store.save(c)
                refresh()
            }
            button(
                53, icon(
                    Items.EGG, t("&aAdd a Pokémon reward"), t("&7For Cobblemon servers. Type the species"), t("&7and any properties in chat, the way"),
                    t("&7/pokegive takes them:"), "&fcharizard shiny level=50"
                )
            ) {
                Prompts.ask(p, t("Type the Pokémon, for example: charizard shiny level=50")) { answer ->
                    val reward = answer?.let { pokemonReward(it) }
                    if (answer != null && reward == null) say(p, t("&cThat is not a species name."))
                    if (reward != null) {
                        c.addReward(reward)
                        Store.save(c)
                    }
                    rewards(p, c, page)
                }
            }
            onOwnItem = { stack, _ ->
                if (!stack.isEmpty) {
                    c.addReward(Reward(displayItem = ItemSpec.of(stack), winCommands = mutableListOf(ItemSpec.giveCommand(stack))))
                    Store.save(c)
                    refresh()
                }
            }
        }.open()
    }

    /**
     * `charizard shiny level=50` as a reward: the command is /pokegive with exactly what was typed,
     * the display is Cobblemon's own model item where that mod is installed and an egg where not.
     */
    private fun pokemonReward(input: String): Reward? {
        val tokens = input.trim().lowercase().split(Regex("\\s+"))
        val species = tokens.first().let { if (':' in it) it else "cobblemon:$it" }
        if (!Regex("[a-z0-9_.-]+:[a-z0-9_./-]+").matches(species)) return null
        // Bare words are aspects (shiny, alolan); key=value pairs are properties only /pokegive reads
        val aspects = tokens.drop(1).filter { Regex("[a-z0-9_-]+").matches(it) }

        val display = if (Registries.ITEM.containsId(Identifier.of("cobblemon", "pokemon_model"))) {
            val list = aspects.joinToString(",") { "\"$it\"" }
            ItemSpec("cobblemon:pokemon_model", nbt = "{\"cobblemon:pokemon_item\":{species:\"$species\",aspects:[$list]}}")
        } else ItemSpec("minecraft:egg")
        display.displayName = "&f" + species.substringAfter(':').replaceFirstChar(Char::uppercase) + if (aspects.isEmpty()) "" else " &7(${aspects.joinToString()})"

        return Reward(displayItem = display, winCommands = mutableListOf("pokegive %player% ${input.trim()}"))
    }

    fun reward(p: ServerPlayerEntity, c: Crate, r: Reward) {
        val save = { Store.save(c) }
        val here = { reward(p, c, r) }

        Menu(p, t("&8Reward: {0}", r.identifier), 4) {
            onChange = save
            val display = r.displayItem

            button(4, icon(r.icon(), null, "", t("&7Id: &f{0}", r.identifier), t("&7Chance: &f{0}%", "%.2f".format(Openings.chance(c, r)))))

            number(10, Items.GOLD_NUGGET, t("Weight"), r.weight, 1.0, 0.0, 1_000_000.0, t("&7Its share of all the weights"), t("&7in the crate is its chance.")) {
                r.weight = it
            }
            text(11, Items.NAME_TAG, t("Display Name"), display.displayName) { display.displayName = it }
            button(12, icon(Items.WRITABLE_BOOK, t("&eDisplay Lore"), t("&7{0} line(s); %chance% works", display.lore?.size ?: 0), "", t("&8Click to edit"))) {
                val lore = display.lore ?: mutableListOf<String>().also { display.lore = it }
                lines(p, t("Reward lore"), lore, save, here)
            }
            number(13, Items.CHEST, t("Display Amount"), display.amount.toDouble(), 1.0, 1.0, 64.0) { display.amount = it.toInt() }
            button(
                14, icon(
                    Items.COMMAND_BLOCK, t("&eWin Commands"), *r.winCommands.take(8).map { "&8${it.take(48)}" }.toTypedArray(), "",
                    t("&7Run as console when this is won."), t("&7%player% is the winner. Type them"), t("&7without the leading /."), "", t("&8Click to edit")
                )
            ) { lines(p, t("Win commands"), r.winCommands, save, here) }
            toggle(15, Items.BELL, t("Broadcast"), r.broadcast, t("&7Announce the win to everyone")) { r.broadcast = it }
            text(16, Items.OAK_SIGN, t("Broadcast Message"), r.broadcastMessage, t("&7- uses the crate's own message")) {
                r.broadcastMessage = it.takeUnless { value -> value == "-" }
            }

            toggle(19, Items.PAPER, t("Win Message"), r.allowWinMessage, t("&7Tell the winner what they won")) { r.allowWinMessage = it }
            text(20, Items.OAK_SIGN, t("Win Message Text"), r.winMessage, t("&7- uses reward.won from messages.json")) {
                r.winMessage = it.takeUnless { value -> value == "-" }
            }
            button(
                21, icon(Items.IRON_DOOR, t("&eRequired Permissions"), t("&7{0} node(s)", r.requiredPermissions.size), t("&7Only players with all of them"), t("&7can roll this reward."), "", t("&8Click to edit"))
            ) { lines(p, t("Required permissions"), r.requiredPermissions, save, here) }
            toggle(22, Items.LEVER, t("Enabled"), r.enabled) { r.enabled = it }
            button(
                23, icon(
                    Items.HOPPER, t("&eItems from your inventory"), t("&7Left-click one: adds the give"), t("&7command for exactly that item."),
                    t("&7Right-click one: makes it the"), t("&7display item.")
                )
            )
            cycle(
                24, Items.NETHER_STAR, t("Rarity"), r.rarity ?: "none", listOf("none") + Store.rarities.keys, t("&7A rarity's weight is shared out among"),
                t("&7the crate's rewards of that rarity.")
            ) { r.rarity = it.takeUnless { value -> value == "none" } }
            number(28, Items.IRON_BARS, t("Win Limit"), r.winLimits.toDouble(), 1.0, -1.0, 1_000_000.0, t("&7Per player. -1 is no limit.")) {
                r.winLimits = it.toInt()
            }
            number(29, Items.BEDROCK, t("Global Win Limit"), r.globalWinLimit.toDouble(), 1.0, -1.0, 1_000_000.0, t("&7For the whole server. -1 is no limit.")) {
                r.globalWinLimit = it.toInt()
            }
            number(
                30, Items.TOTEM_OF_UNDYING, t("Guaranteed Win"), r.guaranteedWin.toDouble(), 1.0, -1.0, 1_000_000.0, t("&7Won for certain by a player who has"),
                t("&7opened this many without it. -1 is off.")
            ) { r.guaranteedWin = it.toInt() }
            number(32, Items.TRIPWIRE_HOOK, t("Required Keys"), r.requiredKeys.toDouble(), 1.0, 1.0, 64.0, t("&7Its price in a SELECTIVE crate")) {
                r.requiredKeys = it.toInt()
            }
            button(25, icon(Items.BARRIER, t("&cDelete Reward"), "", t("&8Shift-click to delete"))) { click ->
                if (click == Click.SHIFT_LEFT || click == Click.SHIFT_RIGHT) {
                    c.rewards.values.remove(r)
                    save()
                    rewards(p, c)
                }
            }
            back(31) { rewards(p, c) }

            onOwnItem = { stack, click ->
                if (!stack.isEmpty) {
                    if (click == Click.RIGHT || click == Click.SHIFT_RIGHT) r.displayItem = ItemSpec.of(stack)
                    else r.winCommands += ItemSpec.giveCommand(stack)
                    changed()
                }
            }
        }.open()
    }

    /** One screen for every list of text: lore, hologram lines, commands, permission nodes. */
    fun lines(p: ServerPlayerEntity, title: String, list: MutableList<String>, save: () -> Unit, back: () -> Unit) {
        val here = { lines(p, title, list, save, back) }

        Menu(p, "&8$title", 6) {
            list.take(45).forEachIndexed { index, line ->
                button(
                    index, icon(raw(ItemStack(Items.PAPER), line), null, t("&7Shown as: &r{0}", line), "", t("&8Left edit  Right remove"), t("&8Shift-left move up"))
                ) { click ->
                    when (click) {
                        Click.RIGHT, Click.SHIFT_RIGHT -> {
                            list.removeAt(index)
                            save()
                            refresh()
                        }

                        Click.SHIFT_LEFT -> if (index > 0) {
                            list.add(index - 1, list.removeAt(index))
                            save()
                            refresh()
                        }

                        else -> Prompts.ask(p, t("Type the new text for line {0} (a single - for a blank line)", index + 1)) { answer ->
                            if (answer != null) {
                                list[index] = if (answer == "-") "" else answer
                                save()
                            }
                            here()
                        }
                    }
                }
            }
            back(45) { back() }
            button(49, icon(Items.LIME_STAINED_GLASS_PANE, t("&aAdd a line"), t("&7Typed in chat, up to 256 characters."), t("&7Anything longer goes in the file."))) {
                Prompts.ask(p, t("Type the new line (a single - for a blank line)")) { answer ->
                    if (answer != null) {
                        list += if (answer == "-") "" else answer
                        save()
                    }
                    here()
                }
            }
        }.open()
    }

    // ---- keys ----------------------------------------------------------------------------------

    fun keys(p: ServerPlayerEntity, page: Int = 0) {
        Menu(p, t("&8Keys"), 6) {
            page(Store.keys.values.toList(), page, { keys(p, it) }) { slot, key ->
                button(
                    slot, icon(
                        Keys.stack(key), null, t("&7Id: &f{0}", key.identifier), t("&7{0} key", if (key.virtual) t("Virtual") else t("Physical")), "",
                        t("&8Left edit  Right take one")
                    )
                ) { click -> if (click == Click.RIGHT) Keys.give(p, key, 1) else key(p, key) }
            }
            back(45) { main(p) }
            button(49, icon(Items.LIME_STAINED_GLASS_PANE, t("&aCreate a key"), t("&7Asks for its id in chat"))) {
                Prompts.ask(p, t("Type the new key's id")) { answer ->
                    val created = answer?.let { Store.createKey(it) }
                    if (answer != null && created == null) say(p, t("&cThat id is already in use."))
                    if (created != null) key(p, created) else keys(p, page)
                }
            }
        }.open()
    }

    fun key(p: ServerPlayerEntity, k: Key) {
        val save = { Store.save(k) }

        Menu(p, t("&8Key: {0}", k.identifier), 3) {
            onChange = save
            button(4, icon(Keys.stack(k), null, "", t("&7Id: &f{0}", k.identifier), t("&7File: &fkeys/{0}.json", k.identifier)))

            text(10, Items.NAME_TAG, t("Display Name"), k.displayName) { k.displayName = it }
            button(11, icon(Items.WRITABLE_BOOK, t("&eLore"), t("&7{0} line(s)", k.item.lore?.size ?: 0), "", t("&8Click to edit"))) {
                val lore = k.item.lore ?: mutableListOf<String>().also { k.item.lore = it }
                lines(p, t("Key lore"), lore, save) { key(p, k) }
            }
            button(12, icon(Items.HOPPER, t("&eKey Item"), t("&7Now: &f{0}", k.item.material), "", t("&7Click an item in your inventory"), t("&7to make the key look like it.")))
            toggle(13, Items.GLOWSTONE_DUST, t("Glowing"), k.glowing) { k.glowing = it }
            toggle(
                14, Items.ENDER_CHEST, t("Virtual Key"), k.virtual, t("&7On: held in the player's wallet"), t("&7(/keys) instead of as an item."),
                t("&7Items already handed out stop"), t("&7working; /crates convertKeys"), t("&7turns them into balance.")
            ) { k.virtual = it }
            toggle(15, Items.LEVER, t("Enabled"), k.enabled) { k.enabled = it }
            button(16, icon(Items.BARRIER, t("&cDelete Key"), t("&7Also unlinks it from every crate."), "", t("&8Shift-click to delete"))) { click ->
                if (click == Click.SHIFT_LEFT || click == Click.SHIFT_RIGHT) {
                    Store.delete(k)
                    keys(p)
                }
            }
            button(19, icon(Items.TRIPWIRE_HOOK, t("&eTake One"), t("&7Gives you this key"))) { Keys.give(p, k, 1) }
            back(22) { keys(p) }

            onOwnItem = { stack, _ ->
                if (!stack.isEmpty) {
                    val lore = k.item.lore
                    k.item = ItemSpec.of(stack.copyWithCount(1)).also { it.lore = lore }
                    changed()
                }
            }
        }.open()
    }

    // ---- animations ----------------------------------------------------------------------------

    fun animations(p: ServerPlayerEntity, page: Int = 0) {
        Menu(p, t("&8Opening animations"), 6) {
            page(Store.animations.entries.toList(), page, { animations(p, it) }) { slot, (id, a) ->
                button(
                    slot, icon(
                        itemOf(a.icon), "&e$id", "&7${a.name}", t("&7Type: &f{0}", a.type), "&8${a.description}", "",
                        t("&8Left edit  Right clone"), t("&8Shift-right delete")
                    )
                ) { click ->
                    when (click) {
                        Click.RIGHT -> Prompts.ask(p, t("Type the id for the copy of {0}", id)) { answer ->
                            val copy = answer?.let { Store.cloneAnimation(id, it) }
                            if (answer != null && copy == null) say(p, t("&cThat id is already in use."))
                            if (copy != null) animation(p, copy) else animations(p, page)
                        }

                        Click.SHIFT_RIGHT -> {
                            Store.deleteAnimation(id)
                            refresh()
                        }

                        else -> animation(p, id)
                    }
                }
            }
            back(45) { main(p) }
        }.open()
    }

    fun animation(p: ServerPlayerEntity, id: String, back: () -> Unit = { animations(p) }) {
        val a = Store.animation(id) ?: return back()
        val gui = !a.type.equals("ROLL", ignoreCase = true)
        val sound = t("&7sound_id;volume;pitch, or - for none")
        fun cleared(value: String) = if (value == "-") "" else value

        Menu(p, t("&8Animation: {0}", id), 4) {
            onChange = { Store.save(id, a) }
            button(4, icon(itemOf(a.icon), "&e$id", t("&7Type: &f{0}", a.type), t("&7File: &fanimations/{0}.json", id.lowercase()), "&8${a.description}"))

            text(10, Items.NAME_TAG, t("Name"), a.name) { a.name = it }
            if (gui) {
                text(11, Items.OAK_SIGN, t("Title"), a.title, t("&7The GUI's title. %crate% %player%")) { a.title = it }
                number(12, Items.LADDER, t("Rows"), a.rows.toDouble(), 1.0, 1.0, 6.0) { a.rows = it.toInt() }
                button(
                    13, icon(
                        Items.ITEM_FRAME, t("&eSlots"), t("&7Track: &f{0}", a.slots.track.joinToString()), t("&7Winning: &f{0}", a.slots.winning),
                        t("&7Markers: &f{0}", a.slots.markers.joinToString()), "", t("&8Click to lay them out")
                    )
                ) { animationSlots(p, id, back) }
                button(14, icon(itemOf(a.filler), t("&eFiller"), t("&7Now: &f{0}", a.filler), "", t("&7Left-click an item in your"), t("&7inventory to use it.")))
                button(15, icon(itemOf(a.marker), t("&eMarker"), t("&7Now: &f{0}", a.marker), "", t("&7Right-click an item in your"), t("&7inventory to use it.")))
                toggle(16, Items.MAGENTA_GLAZED_TERRACOTTA, t("Rainbow Filler"), a.rainbowFiller, t("&7CSGO type only")) { a.rainbowFiller = it }
            }

            number(19, Items.REPEATER, t("Spin Steps"), a.timing.spinSteps.toDouble(), 1.0, 1.0, 400.0) { a.timing.spinSteps = it.toInt() }
            number(20, Items.SOUL_SAND, t("Slow-down Steps"), a.timing.slowDownSteps.toDouble(), 1.0, 0.0, 100.0, t("&7Each of the last steps takes"), t("&7a tick longer than the one before.")) {
                a.timing.slowDownSteps = it.toInt()
            }
            number(21, Items.CLOCK, t("Ticks Per Step"), a.timing.ticksPerStep.toDouble(), 1.0, 1.0, 40.0) { a.timing.ticksPerStep = it.toInt() }
            if (gui) {
                number(22, Items.CLOCK, t("Result Hold Ticks"), a.timing.resultHoldTicks.toDouble(), 5.0, 0.0, 400.0) { a.timing.resultHoldTicks = it.toInt() }
            }
            text(23, Items.NOTE_BLOCK, t("Start Sound"), a.sounds.start, sound) { a.sounds.start = cleared(it) }
            text(24, Items.NOTE_BLOCK, t("Tick Sound"), a.sounds.tick, sound) { a.sounds.tick = cleared(it) }
            text(25, Items.NOTE_BLOCK, t("Win Sound"), a.sounds.win, sound) { a.sounds.win = cleared(it) }

            button(28, icon(Items.ENDER_PEARL, t("&eTest Play"), t("&7Plays it with the first crate"), t("&7that has rewards. Nothing is given."))) {
                val sample = Store.crates.values.firstOrNull { Openings.rollable(null, it).isNotEmpty() }
                if (sample == null) say(p, t("&cThere is no crate with rewards to play it with."))
                else {
                    p.closeHandledScreen()
                    Openings.tryOpen(p, sample, Openings.nearest(p, sample), test = true, animationId = id)
                }
            }
            back(31) { back() }

            if (gui) onOwnItem = { stack, click ->
                if (!stack.isEmpty) {
                    val item = Registries.ITEM.getId(stack.item).toString()
                    if (click == Click.RIGHT || click == Click.SHIFT_RIGHT) a.marker = item else a.filler = item
                    changed()
                }
            }
        }.open()
    }

    /** The animation's own grid: click its slots to say what each one is. */
    fun animationSlots(p: ServerPlayerEntity, id: String, back: () -> Unit) {
        val a = Store.animation(id) ?: return back()
        say(p, t("Left-click: add or remove a track slot (the order you click is the order it runs). Right-click: the winning slot. Shift-click: a marker. Click your own inventory to go back."))

        Menu(p, t("&8Slots: {0}", id), a.rows.coerceIn(1, 6)) {
            for (slot in 0 until size) {
                val trackIndex = a.slots.track.indexOf(slot)
                val stack = when {
                    slot == a.slots.winning -> icon(Items.YELLOW_STAINED_GLASS_PANE, t("&eWinning slot") + if (trackIndex >= 0) t(" &7(track #{0})", trackIndex + 1) else "")
                    trackIndex >= 0 -> icon(Items.LIGHT_BLUE_STAINED_GLASS_PANE, t("&bTrack #{0}", trackIndex + 1)).copyWithCount(trackIndex + 1)
                    slot in a.slots.markers -> icon(Items.LIME_STAINED_GLASS_PANE, t("&aMarker"))
                    else -> icon(Items.GRAY_STAINED_GLASS_PANE, t("&8Slot {0}", slot))
                }
                button(slot, stack) { click ->
                    when (click) {
                        Click.LEFT -> if (!a.slots.track.remove(slot as Any)) a.slots.track.add(slot)
                        Click.RIGHT -> a.slots.winning = slot
                        else -> if (!a.slots.markers.remove(slot as Any)) a.slots.markers.add(slot)
                    }
                    Store.save(id, a)
                    refresh()
                }
            }
            onOwnItem = { _, _ -> animation(p, id, back) }
        }.open()
    }

    // ---- rarities ------------------------------------------------------------------------------

    fun rarities(p: ServerPlayerEntity) {
        Menu(p, t("&8Rarities"), 6) {
            page(Store.rarities.values.toList(), 0, {}) { slot, r ->
                button(
                    slot, icon(Items.NAME_TAG, r.displayName, t("&7Id: &f{0}", r.identifier), t("&7Weight: &f{0}", r.weight), "", t("&8Left edit  Shift-right delete"))
                ) { click ->
                    if (click == Click.SHIFT_RIGHT) {
                        Store.rarities.remove(r.identifier)
                        Store.saveRarities()
                        refresh()
                    } else rarity(p, r)
                }
            }
            back(45) { main(p) }
            button(49, icon(Items.LIME_STAINED_GLASS_PANE, t("&aCreate a rarity"), t("&7Asks for its id in chat"))) {
                Prompts.ask(p, t("Type the new rarity's id")) { answer ->
                    val id = answer?.let { Store.slug(it) }
                    if (id != null && id !in Store.rarities) {
                        Store.rarities[id] = Rarity(id, "&f$id", 1.0)
                        Store.saveRarities()
                    }
                    rarities(p)
                }
            }
        }.open()
    }

    fun rarity(p: ServerPlayerEntity, r: Rarity) {
        Menu(p, t("&8Rarity: {0}", r.identifier), 3) {
            onChange = { Store.saveRarities() }
            text(11, Items.NAME_TAG, t("Display Name"), r.displayName, t("&7%rarity% in messages")) { r.displayName = it }
            number(
                13, Items.GOLD_NUGGET, t("Weight"), r.weight, 1.0, 0.0, 1_000_000.0, t("&7How often this tier is rolled against"),
                t("&7the other tiers present in a crate.")
            ) { r.weight = it }
            back(22) { rarities(p) }
        }.open()
    }

    // ---- what players see ----------------------------------------------------------------------

    /** The lines a reward's rarity and win limits add under whatever lore it has. */
    private fun extras(p: ServerPlayerEntity, c: Crate, r: Reward): Array<String> {
        val lines = ArrayList<String>()
        Openings.rarityOf(r)?.let { lines += Messages.raw("gui.prize.rarity", "rarity" to it.displayName) }
        if (r.winLimits >= 0) {
            lines += Messages.raw("gui.prize.limit", "won" to "${Progress.wins(p.uuid, c.identifier, r.identifier)}", "limit" to "${r.winLimits}")
        }
        if (r.globalWinLimit >= 0) {
            val left = (r.globalWinLimit - Progress.globalWins(c.identifier, r.identifier)).coerceAtLeast(0)
            lines += Messages.raw("gui.prize.global-limit", "left" to "$left")
        }
        return lines.filter { it.isNotBlank() }.toTypedArray()
    }

    /** Sneak-clicking a crate: how many to open in one go. */
    fun massOpen(p: ServerPlayerEntity, c: Crate, pos: WorldBlockPos?) {
        val limit = c.massOpening.maxAmount
        val held = Keys.count(p, c) / c.keysPerOpening.coerceAtLeast(1)
        val keysDecide = c.keyRequired && !(c.openCost.active && c.openCost.keySkipsCost)
        val most = if (keysDecide) held.coerceAtMost(limit) else limit
        val lore = Messages.raw("gui.mass.keys", "amount" to "${Keys.count(p, c)}")

        Menu(p, Messages.raw("gui.mass.title", "crate_name" to c.displayName), 3) {
            listOf(1, 5, 10, 32, 64).filter { it <= limit }.forEachIndexed { index, amount ->
                button(10 + index, icon(ItemStack(Items.CHEST, amount), Messages.raw("gui.mass.option", "amount" to "$amount"), lore)) {
                    p.closeHandledScreen()
                    // One is an ordinary opening, animation and all
                    if (amount == 1) Openings.tryOpen(p, c, pos) else Openings.massOpen(p, c, amount)
                }
            }
            button(16, icon(Items.ENDER_CHEST, Messages.raw("gui.mass.all", "amount" to "$most"), lore)) {
                p.closeHandledScreen()
                Openings.massOpen(p, c, most.coerceAtLeast(1))
            }
        }.open()
    }

    /** What a mass opening gave, one icon per distinct reward. */
    fun summary(p: ServerPlayerEntity, won: Map<Reward, Int>) {
        Menu(p, Messages.raw("gui.summary.title"), 6) {
            won.entries.sortedByDescending { it.value }.take(size).forEachIndexed { slot, (reward, times) ->
                button(slot, icon(reward.icon(), null, Messages.raw("gui.summary.count", "amount" to "$times")))
            }
        }.open()
    }

    /** A SELECTIVE crate: the rewards this player can still take, each at its price. */
    fun select(p: ServerPlayerEntity, c: Crate, page: Int = 0) {
        Menu(p, Messages.raw("gui.select.title", "crate_name" to c.displayName), 6) {
            page(Openings.rollable(p, c), page, { select(p, c, it) }) { slot, r ->
                val price = Messages.raw("gui.select.cost", "amount" to "${r.requiredKeys.coerceAtLeast(1)}")
                button(slot, icon(r.icon(), null, *extras(p, c, r), price)) {
                    if (Openings.select(p, c, r)) refresh() else p.closeHandledScreen()
                }
            }
        }.open()
    }

    // ---- migrations and preview ----------------------------------------------------------------

    fun migrations(p: ServerPlayerEntity) {
        fun report(apply: Boolean) {
            p.closeHandledScreen()
            val lines = Store.migrate(apply)
            say(p, if (apply) t("&aMigrated. The original files are under config/pebbles-crate/backups/.") else t("This is what migrating would do:"))
            if (lines.isEmpty()) say(p, t("Nothing is in the old format.")) else lines.forEach { say(p, "&f- $it") }
        }

        Menu(p, t("&8Migrations"), 3) {
            button(
                11, icon(Items.SPYGLASS, t("&ePreview"), t("&7{0} old-format crate file(s).", Store.legacy.size), t("&7Lists what would be rewritten."), t("&7Changes nothing."))
            ) { report(false) }
            button(
                15, icon(
                    Items.HOPPER, t("&aMigrate"), t("&7Rewrites old crate files as"), t("&7crates/, keys/ and locations.json."),
                    t("&7Originals are moved to backups/."), "", t("&8Shift-click to migrate")
                )
            ) { click -> if (click == Click.SHIFT_LEFT || click == Click.SHIFT_RIGHT) report(true) }
            back(22) { main(p) }
        }.open()
    }

    /** The read-only reward list a player gets from the crate's preview click. */
    fun preview(p: ServerPlayerEntity, c: Crate, page: Int = 0) {
        Menu(p, c.displayName, 6) {
            page(c.rewards.values.filter { it.enabled && it.weight > 0 }, page, { preview(p, c, it) }) { slot, r ->
                val chance = "%.2f".format(Openings.chance(c, r))
                val spec = r.displayItem
                val lore = spec.lore
                // A reward with lore of its own decides for itself whether the chance is shown.
                val stack = if (lore != null) {
                    ItemSpec(
                        spec.material, spec.amount, spec.displayName,
                        lore.map { fillPlaceholders(it.replace("{chance}", chance).replace("%chance%", chance), reward = r.name()) }.toMutableList(),
                        spec.nbt
                    ).toStack()
                } else icon(spec.toStack(), null, Messages.raw("gui.prize.chance", "chance" to chance))
                button(slot, icon(stack, null, *extras(p, c, r)))
            }
        }.open()
    }
}
