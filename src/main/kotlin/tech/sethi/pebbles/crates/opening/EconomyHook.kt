package tech.sethi.pebbles.crates.opening

import eu.pb4.common.economy.api.CommonEconomy
import eu.pb4.common.economy.api.EconomyCurrency
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import tech.sethi.pebbles.crates.PebblesCrate
import tech.sethi.pebbles.crates.model.OpenCost

/**
 * Open costs paid in money, through Patbox's Common Economy API - the one interface the Fabric
 * economy mods that support it share. Only ever touched when that mod is installed: nothing else in
 * the mod may reference this class, or a server without it would fail to load.
 */
object EconomyHook {
    /** The currency a cost names, or the server's first when it names none. */
    private fun currency(server: MinecraftServer, cost: OpenCost): EconomyCurrency? =
        cost.currency.takeIf { it.isNotBlank() }?.let { Identifier.tryParse(it) }?.let { CommonEconomy.getCurrency(server, it) }
            ?: CommonEconomy.getCurrencies(server).firstOrNull()

    private fun units(currency: EconomyCurrency, cost: OpenCost): Long? = try {
        currency.parseValue(cost.amount.toBigDecimal().toPlainString())
    } catch (e: NumberFormatException) {
        null
    }

    /** False when there is no such currency, no account holding it, or not enough in it. */
    fun take(player: ServerPlayerEntity, cost: OpenCost): Boolean {
        val currency = currency(player.server, cost) ?: return false
        val amount = units(currency, cost) ?: return false
        return CommonEconomy.getAccounts(player, currency).any { it.decreaseBalance(amount).isSuccessful }
    }

    fun format(cost: OpenCost): String {
        val server = PebblesCrate.server ?: return "${cost.amount}"
        val currency = currency(server, cost) ?: return "${cost.amount}"
        return units(currency, cost)?.let { currency.formatValue(it, false) } ?: "${cost.amount}"
    }
}
