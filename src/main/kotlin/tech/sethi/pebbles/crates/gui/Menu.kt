package tech.sethi.pebbles.crates.gui

import net.minecraft.component.DataComponentTypes
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.entity.player.PlayerInventory
import net.minecraft.inventory.SimpleInventory
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.screen.GenericContainerScreenHandler
import net.minecraft.screen.SimpleNamedScreenHandlerFactory
import net.minecraft.screen.slot.SlotActionType
import net.minecraft.server.network.ServerPlayerEntity
import tech.sethi.pebbles.crates.config.t
import tech.sethi.pebbles.crates.opening.CHEST_TYPES
import tech.sethi.pebbles.crates.util.setLore
import tech.sethi.pebbles.crates.util.styledText
import java.util.UUID

enum class Click { LEFT, RIGHT, SHIFT_LEFT, SHIFT_RIGHT, DROP, OTHER }

/** A named stack with lore, written the way config text is (`&` codes). */
fun icon(stack: ItemStack, name: String?, vararg lore: String): ItemStack {
    val copy = stack.copy()
    if (name != null) copy.set(DataComponentTypes.CUSTOM_NAME, styledText(name))
    val lines = (copy.get(DataComponentTypes.LORE)?.lines.orEmpty()) + lore.map { styledText(it) }
    if (lines.isNotEmpty()) setLore(copy, lines)
    return copy
}

fun icon(item: Item, name: String, vararg lore: String): ItemStack = icon(ItemStack(item), name, *lore)

/**
 * A chest screen made of buttons. [build] lays the buttons out and runs again on every [refresh],
 * so a screen always shows what the objects it edits hold right now.
 *
 * No click ever moves an item: slots only run their action, and a click on the viewer's own
 * inventory is handed to [onOwnItem] with a copy of what was clicked. That is how items get into the
 * editor - nothing leaves the admin's inventory, so nothing can be lost or duplicated by a menu.
 */
class Menu(
    val player: ServerPlayerEntity, private val title: String, private val rows: Int, private val build: Menu.() -> Unit
) {
    private val inventory = SimpleInventory(rows * 9)
    private val actions = HashMap<Int, (Click) -> Unit>()

    /** Called with a copy of the stack (possibly empty) the viewer clicked in their own inventory. */
    var onOwnItem: ((ItemStack, Click) -> Unit)? = null

    /** Run after every edit a helper below makes, before the screen is redrawn: the save hook. */
    var onChange: () -> Unit = {}

    val size: Int get() = rows * 9

    fun button(slot: Int, stack: ItemStack, action: ((Click) -> Unit)? = null) {
        if (slot !in 0 until size) return
        inventory.setStack(slot, stack)
        if (action != null) actions[slot] = action else actions.remove(slot)
    }

    fun refresh() {
        inventory.clear()
        actions.clear()
        onOwnItem = null
        build()
    }

    fun changed() {
        onChange()
        refresh()
    }

    fun open() {
        refresh()
        player.openHandledScreen(SimpleNamedScreenHandlerFactory({ syncId, playerInventory, _ ->
            Handler(syncId, playerInventory)
        }, styledText(title)))
    }

    private inner class Handler(syncId: Int, playerInventory: PlayerInventory) :
        GenericContainerScreenHandler(CHEST_TYPES[rows - 1], syncId, playerInventory, inventory, rows) {

        override fun onSlotClick(slot: Int, button: Int, action: SlotActionType, clicker: PlayerEntity) {
            if (slot < 0 || slot >= slots.size) return
            val click = when (action) {
                SlotActionType.PICKUP -> if (button == 1) Click.RIGHT else Click.LEFT
                SlotActionType.QUICK_MOVE -> if (button == 1) Click.SHIFT_RIGHT else Click.SHIFT_LEFT
                SlotActionType.THROW -> Click.DROP
                else -> Click.OTHER
            }
            if (click == Click.OTHER) return

            if (slot < size) actions[slot]?.invoke(click)
            else onOwnItem?.invoke(slots[slot].stack.copy(), click)
        }

        override fun quickMove(clicker: PlayerEntity, slot: Int): ItemStack = ItemStack.EMPTY
    }

    // ---- the editing vocabulary every screen is written in -------------------------------------

    fun back(slot: Int, to: () -> Unit) = button(slot, icon(Items.ARROW, t("&7Back"))) { to() }

    fun toggle(slot: Int, item: Item, name: String, value: Boolean, vararg lore: String, set: (Boolean) -> Unit) =
        button(slot, icon(item, "&e$name", t("&7Now: {0}", if (value) t("&aon") else t("&coff")), *lore, "", t("&8Click to toggle"))) {
            set(!value)
            changed()
        }

    /** Left adds a step, right takes one, shift makes it ten steps, Q types the exact number. */
    fun number(
        slot: Int, item: Item, name: String, value: Double, step: Double, min: Double, max: Double, vararg lore: String,
        set: (Double) -> Unit
    ) = button(
        slot, icon(
            item, "&e$name", t("&7Now: &f{0}", trim(value)), *lore, "", t("&8Left +{0}  Right -{0}", trim(step)),
            t("&8Shift x10  Q to type it")
        )
    ) { click ->
        if (click == Click.DROP) {
            Prompts.ask(player, t("Type the new value for {0}", name)) { answer ->
                answer?.toDoubleOrNull()?.let { set(it.coerceIn(min, max)); onChange() }
                open()
            }
            return@button
        }
        val delta = step * (if (click == Click.SHIFT_LEFT || click == Click.SHIFT_RIGHT) 10 else 1) * (if (click == Click.RIGHT || click == Click.SHIFT_RIGHT) -1 else 1)
        // Rounded so 0.1 steps do not drift into 0.30000000000000004 in the file
        set((Math.round((value + delta) * 1000) / 1000.0).coerceIn(min, max))
        changed()
    }

    /** Click, then type the value in chat. */
    fun text(slot: Int, item: Item, name: String, value: String?, vararg lore: String, set: (String) -> Unit) =
        button(slot, icon(item, "&e$name", t("&7Now: &f{0}", value ?: t("&8(not set)")), *lore, "", t("&8Click to type it in chat"))) {
            Prompts.ask(player, t("Type the new {0}", name)) { answer ->
                if (answer != null) {
                    set(answer)
                    onChange()
                }
                open()
            }
        }

    /** Left is the next option, right the previous one. */
    fun cycle(slot: Int, item: Item, name: String, value: String, options: List<String>, vararg lore: String, set: (String) -> Unit) =
        button(slot, icon(item, "&e$name", t("&7Now: &f{0}", value), *lore, "", t("&8Left next  Right previous"))) { click ->
            if (options.isEmpty()) return@button
            val index = options.indexOfFirst { it.equals(value, ignoreCase = true) }
            val step = if (click == Click.RIGHT || click == Click.SHIFT_RIGHT) -1 else 1
            set(options[Math.floorMod(index + step, options.size)])
            changed()
        }

    /**
     * A page of [items] in the top five rows with the pager on the bottom one. Returns nothing; the
     * caller fills the remaining bottom-row slots itself.
     */
    fun <T> page(items: List<T>, page: Int, turn: (Int) -> Unit, draw: (slot: Int, item: T) -> Unit) {
        val perPage = size - 9
        val pages = ((items.size - 1) / perPage + 1).coerceAtLeast(1)
        val current = page.coerceIn(0, pages - 1)
        items.drop(current * perPage).take(perPage).forEachIndexed { slot, item -> draw(slot, item) }
        if (current > 0) button(size - 6, icon(Items.ARROW, t("&7Previous page"))) { turn(current - 1) }
        if (current < pages - 1) button(size - 4, icon(Items.ARROW, t("&7Next page"))) { turn(current + 1) }
    }

    private fun trim(value: Double): String = if (value == Math.floor(value)) "${value.toLong()}" else "$value"
}

/**
 * Text input: the screen closes, the next chat line the admin sends is the answer, and it never
 * reaches chat. `cancel` (or leaving) abandons it.
 */
object Prompts {
    private val pending = HashMap<UUID, (String?) -> Unit>()

    fun ask(player: ServerPlayerEntity, question: String, then: (String?) -> Unit) {
        player.closeHandledScreen()
        player.sendMessage(styledText("&6[Crates] " + t("&e{0} &7in chat, or &c{1}&7.", question, "cancel")), false)
        pending[player.uuid] = then
    }

    /** True when the line was an answer and must not be broadcast. */
    fun answer(player: ServerPlayerEntity, message: String): Boolean {
        val then = pending.remove(player.uuid) ?: return false
        // Chat can arrive off the server thread; everything a callback touches lives on it.
        player.server.execute { then(message.trim().takeUnless { it.equals("cancel", ignoreCase = true) }) }
        return true
    }

    fun forget(player: UUID) {
        pending.remove(player)
    }
}
