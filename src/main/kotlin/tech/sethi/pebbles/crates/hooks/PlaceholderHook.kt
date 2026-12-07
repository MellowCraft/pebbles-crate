package tech.sethi.pebbles.crates.hooks

import eu.pb4.placeholders.api.PlaceholderContext
import eu.pb4.placeholders.api.PlaceholderResult
import eu.pb4.placeholders.api.Placeholders
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import tech.sethi.pebbles.crates.data.Progress
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.opening.Openings

/**
 * The Text Placeholder API, in both directions: this mod's numbers for scoreboards, tab lists and
 * anything else that reads placeholders, and other mods' placeholders inside hologram lines.
 *
 * Only ever touched when that mod is installed (see `PebblesCrate.placeholderApi`).
 */
object PlaceholderHook {
    private fun register(name: String, value: (ServerPlayerEntity, String?) -> String?) {
        Placeholders.register(Identifier.of("pebbles", name)) { context, argument ->
            val player = context.player() ?: return@register PlaceholderResult.invalid("No player")
            value(player, argument)?.let { PlaceholderResult.value(it) } ?: PlaceholderResult.invalid("Unknown id")
        }
    }

    fun register() {
        // %pebbles:keys vote%
        register("keys") { player, id -> Store.keys[id]?.let { "${Keys.count(player, it)}" } }
        // %pebbles:cooldown vote%
        register("cooldown") { player, id -> Store.crates[id]?.let { "${Openings.cooldownLeft(player, it)}" } }
        // %pebbles:totalopened% for every crate, %pebbles:totalopened vote% for one
        register("totalopened") { player, id ->
            if (id.isNullOrBlank()) "${Progress.totalOpenings(player.uuid)}"
            else Store.crates[id]?.let { "${Progress.openings(player.uuid, it.identifier)}" }
        }
    }

    fun parse(text: Text, player: ServerPlayerEntity): Text = Placeholders.parseText(text, PlaceholderContext.of(player))
}
