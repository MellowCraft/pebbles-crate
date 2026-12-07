package tech.sethi.pebbles.crates.keys

import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.NbtComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.nbt.NbtCompound
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import tech.sethi.pebbles.crates.config.Messages
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.Key
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.util.setLore
import tech.sethi.pebbles.crates.util.styledText

/**
 * Everything that touches keys as a player holds them: an item carrying the key's id in its custom
 * data, or a balance in the wallet when the key is virtual. A crate asks for a number of keys across
 * all the keys linked to it and never cares which kind any of them is.
 */
object Keys {
    private const val KEY_TAG = "PebblesKey"
    private const val CRATE_TAG = "PebblesCrate"

    /** What key and placer items carried before 3.0: the crate's name, on both. */
    private const val LEGACY_TAG = "CrateName"

    private fun tagOf(stack: ItemStack, tag: String): String? =
        stack.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt()?.getString(tag)?.takeIf { it.isNotEmpty() }

    private fun tagged(stack: ItemStack, tag: String, value: String): ItemStack {
        val nbt = stack.get(DataComponentTypes.CUSTOM_DATA)?.copyNbt() ?: NbtCompound()
        nbt.putString(tag, value)
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt))
        return stack
    }

    fun stack(key: Key, amount: Int = 1): ItemStack {
        val stack = key.item.toStack().copyWithCount(amount)
        stack.set(DataComponentTypes.CUSTOM_NAME, styledText(key.displayName))
        if (key.glowing) stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        return tagged(stack, KEY_TAG, key.identifier)
    }

    /** The key an item is, including items minted before the migration for a crate of that name. */
    fun keyOf(stack: ItemStack): Key? {
        if (stack.isEmpty) return null
        tagOf(stack, KEY_TAG)?.let { return Store.keys[it] }

        val legacyName = tagOf(stack, LEGACY_TAG) ?: return null
        // Compared as ids, not text: old configs often wrote the material without its namespace
        val material = Registries.ITEM.getId(stack.item)
        return Store.keys.values.firstOrNull {
            it.legacyNames?.contains(legacyName) == true && Identifier.tryParse(it.item.material) == material
        }
    }

    fun isKey(stack: ItemStack): Boolean = keyOf(stack) != null

    /** The paper that turns a block into a crate. */
    fun placer(crate: Crate): ItemStack {
        val stack = ItemStack(Items.PAPER)
        stack.set(DataComponentTypes.CUSTOM_NAME, styledText(crate.displayName))
        setLore(stack, Messages.list("crate.transformer.lore", "crate_name" to crate.identifier))
        return tagged(stack, CRATE_TAG, crate.identifier)
    }

    fun placerCrate(stack: ItemStack): Crate? {
        if (stack.item != Items.PAPER) return null
        return (tagOf(stack, CRATE_TAG) ?: tagOf(stack, LEGACY_TAG))?.let { Store.crateByName(it) }
    }

    private fun physical(player: ServerPlayerEntity, key: Key): List<ItemStack> =
        (player.inventory.main + player.inventory.offHand).filter { keyOf(it) === key }

    fun count(player: ServerPlayerEntity, key: Key): Int =
        if (KeyManager.isVirtual(key)) KeyManager.getBalance(player.uuid, key.identifier)
        else physical(player, key).sumOf { it.count }

    private fun linked(crate: Crate): List<Key> = crate.linkedKeysIds.mapNotNull { Store.keys[it] }.filter { it.enabled }

    fun count(player: ServerPlayerEntity, crate: Crate): Int = linked(crate).sumOf { count(player, it) }

    /** Takes up to [amount] of one key and says how many it actually took. */
    fun take(player: ServerPlayerEntity, key: Key, amount: Int): Int {
        if (KeyManager.isVirtual(key)) {
            val taken = amount.coerceAtMost(KeyManager.getBalance(player.uuid, key.identifier))
            return if (taken > 0 && KeyManager.consume(player.uuid, key.identifier, taken)) taken else 0
        }

        var left = amount
        for (stack in physical(player, key)) {
            if (left <= 0) break
            val taken = left.coerceAtMost(stack.count)
            stack.decrement(taken)
            left -= taken
        }
        return amount - left
    }

    /** Takes [amount] keys - one opening's worth unless told otherwise - or nothing when the player is short. */
    fun take(player: ServerPlayerEntity, crate: Crate, amount: Int = crate.keysPerOpening.coerceAtLeast(1)): Boolean {
        var left = amount
        if (count(player, crate) < left) return false
        for (key in linked(crate)) {
            if (left <= 0) break
            left -= take(player, key, left)
        }
        return true
    }

    /** False when a virtual key could not be credited: the wallet is not loaded, or not running. */
    fun give(player: ServerPlayerEntity, key: Key, amount: Int): Boolean {
        if (KeyManager.isVirtual(key)) {
            if (!KeyManager.isReady(player.uuid) || !KeyManager.add(player.uuid, key.identifier, amount)) return false
            Messages.send(player, "key.received-virtual", "amount" to "$amount", "crate_name" to key.identifier)
            return true
        }

        // A key item may stack to 16, or to 1; one oversized stack would be dropped on the floor.
        val template = stack(key)
        var left = amount
        while (left > 0) {
            val size = left.coerceAtMost(template.maxCount)
            player.inventory.offerOrDrop(template.copyWithCount(size))
            left -= size
        }
        Messages.send(
            player, "key.received-physical", "amount" to "$amount", "key_name" to key.displayName, "crate_name" to key.identifier
        )
        return true
    }

    /** The name of the key a crate wants, for the "you need a key" line. */
    fun nameFor(crate: Crate): String = linked(crate).firstOrNull()?.displayName ?: crate.displayName

    fun missingText(crate: Crate, amount: Int = crate.keysPerOpening.coerceAtLeast(1)): Text = Messages.text(
        "crate.need-keys",
        "amount" to "$amount",
        "key_name" to nameFor(crate),
        "crate_name" to crate.displayName
    )
}
