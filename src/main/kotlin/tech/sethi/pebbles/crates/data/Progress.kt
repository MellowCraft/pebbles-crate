package tech.sethi.pebbles.crates.data

import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import tech.sethi.pebbles.crates.keys.Keys
import tech.sethi.pebbles.crates.model.Crate
import tech.sethi.pebbles.crates.model.Reward
import tech.sethi.pebbles.crates.model.Store
import tech.sethi.pebbles.crates.opening.Openings
import tech.sethi.pebbles.crates.util.TickHandler
import java.io.File
import java.time.LocalDateTime
import java.time.YearMonth
import java.util.UUID

/**
 * What the server remembers about each player and crate, in `config/pebbles-crate/playerdata/`:
 *
 * - `progress.json` - openings counted, rewards won (for win limits), openings since each guaranteed
 *   reward, and whatever is waiting for a player who was offline. Written a few seconds after it
 *   changes, and on shutdown.
 * - `in-flight.json` - the openings running right now. Written the instant a key is taken and
 *   cleared the instant the reward is given, so a crash in between costs nobody their prize: on the
 *   next start whatever is still listed is queued for its player.
 *
 * And, under `logs/`, one line per opening - who, when, which crate, which reward.
 */
object Progress {
    private val logger = LoggerFactory.getLogger("pebbles-crates")
    private val dir = File("config/pebbles-crate/playerdata")
    private val file = File(dir, "progress.json")
    private val journalFile = File(dir, "in-flight.json")
    private val logDir = File("config/pebbles-crate/logs")

    private const val FLUSH_TICKS = 200L
    private const val KEY_RETRY_TICKS = 40L
    private const val KEY_RETRIES = 10

    class Pending(var crate: String = "", var reward: String = "")

    class PlayerProgress(
        var name: String = "",
        var openings: MutableMap<String, Int> = LinkedHashMap(),
        /** crate -> reward -> times won */
        var wins: MutableMap<String, MutableMap<String, Int>> = LinkedHashMap(),
        /** crate -> guaranteed reward -> openings since it was last won */
        var sinceWin: MutableMap<String, MutableMap<String, Int>> = LinkedHashMap(),
        /** Keys granted while the player was offline. */
        var pendingKeys: MutableMap<String, Int> = LinkedHashMap(),
        /** Rewards owed from openings a crash cut short. */
        var pendingRewards: MutableList<Pending> = ArrayList(),
    )

    private class Data(
        var players: MutableMap<String, PlayerProgress> = LinkedHashMap(),
        var globalWins: MutableMap<String, MutableMap<String, Int>> = LinkedHashMap(),
    )

    private class Journal(var openings: MutableMap<String, Pending> = LinkedHashMap())

    private var data = Data()
    private var journal = Journal()
    private var dirty = false

    private fun <T> read(source: File, type: Class<T>): T? = try {
        if (source.exists()) Store.gson.fromJson(source.readText(), type) else null
    } catch (e: Exception) {
        logger.error("[Pebbles-Crates] ${source.path} is not readable; it is left untouched and ignored", e)
        null
    }

    private fun write(target: File, value: Any) {
        try {
            target.parentFile?.mkdirs()
            target.writeText(Store.gson.toJson(value))
        } catch (e: Exception) {
            logger.error("[Pebbles-Crates] Could not write ${target.path}", e)
        }
    }

    fun load() {
        data = read(file, Data::class.java) ?: Data()

        // Whatever is still in the journal had its key taken and never got its reward.
        val interrupted = read(journalFile, Journal::class.java)?.openings.orEmpty()
        journal = Journal()
        if (interrupted.isNotEmpty()) {
            interrupted.forEach { (uuid, pending) -> data.players.getOrPut(uuid) { PlayerProgress() }.pendingRewards += pending }
            logger.warn("[Pebbles-Crates] ${interrupted.size} opening(s) were cut short by a crash; each reward is given when its player next joins")
            dirty = true
            flush()
            write(journalFile, journal)
        }
    }

    fun flush() {
        if (!dirty) return
        dirty = false
        write(file, data)
    }

    fun tick() {
        if (dirty && TickHandler.currentTick % FLUSH_TICKS == 0L) flush()
    }

    private fun of(uuid: UUID): PlayerProgress = data.players.getOrPut(uuid.toString()) { PlayerProgress() }

    // ---- counts --------------------------------------------------------------------------------

    fun openings(uuid: UUID, crate: String): Int = data.players[uuid.toString()]?.openings?.get(crate) ?: 0

    fun totalOpenings(uuid: UUID): Int = data.players[uuid.toString()]?.openings?.values?.sum() ?: 0

    fun wins(uuid: UUID, crate: String, reward: String): Int = data.players[uuid.toString()]?.wins?.get(crate)?.get(reward) ?: 0

    fun globalWins(crate: String, reward: String): Int = data.globalWins[crate]?.get(reward) ?: 0

    /** Whether the reward's limits still let this player - or, with no player, anyone - win it. */
    fun available(uuid: UUID?, crate: Crate, reward: Reward): Boolean {
        if (reward.globalWinLimit >= 0 && globalWins(crate.identifier, reward.identifier) >= reward.globalWinLimit) return false
        return uuid == null || reward.winLimits < 0 || wins(uuid, crate.identifier, reward.identifier) < reward.winLimits
    }

    /**
     * The reward this player is owed on their next opening, if any in [pool] has gone unwon for as
     * long as it promises. With several due at once the rarest promise is kept first; the others
     * stay due and follow on the next openings.
     */
    fun guaranteed(uuid: UUID, crate: Crate, pool: List<Reward>): Reward? {
        val since = data.players[uuid.toString()]?.sinceWin?.get(crate.identifier).orEmpty()
        return pool.filter { it.guaranteedWin > 0 && (since[it.identifier] ?: 0) + 1 >= it.guaranteedWin }
            .maxByOrNull { it.guaranteedWin }
    }

    /** One opening of [crate] that landed on [reward]: counted, and written to the opening log. */
    fun record(uuid: UUID, name: String, crate: Crate, reward: Reward) {
        val player = of(uuid)
        player.name = name
        player.openings.merge(crate.identifier, 1, Int::plus)
        player.wins.getOrPut(crate.identifier) { LinkedHashMap() }.merge(reward.identifier, 1, Int::plus)
        data.globalWins.getOrPut(crate.identifier) { LinkedHashMap() }.merge(reward.identifier, 1, Int::plus)

        val since = player.sinceWin.getOrPut(crate.identifier) { LinkedHashMap() }
        for (other in crate.rewards.values) {
            if (other.guaranteedWin <= 0) continue
            if (other === reward) since[other.identifier] = 0 else since.merge(other.identifier, 1, Int::plus)
        }
        dirty = true

        try {
            logDir.mkdirs()
            File(logDir, "openings-${YearMonth.now()}.log").appendText(
                listOf(LocalDateTime.now().withNano(0), name, uuid, crate.identifier, reward.identifier, reward.name()).joinToString("\t") + "\n"
            )
        } catch (e: Exception) {
            logger.warn("[Pebbles-Crates] Could not write the opening log: ${e.message}")
        }
    }

    /** The most recent openings by a player of that name, newest first. Reads the log files. */
    fun history(name: String, count: Int): List<String> {
        val found = ArrayList<String>()
        val logs = logDir.listFiles { _, file -> file.startsWith("openings-") }?.sortedByDescending { it.name }.orEmpty()
        for (log in logs) {
            for (line in log.readLines().asReversed()) {
                val parts = line.split('\t')
                if (parts.size < 6 || !parts[1].equals(name, ignoreCase = true)) continue
                found += "${parts[0].replace('T', ' ')}  ${parts[3]}: ${parts[5]}"
                if (found.size >= count) return found
            }
        }
        return found
    }

    fun resetOpenings(uuid: UUID, crate: String?) {
        val player = data.players[uuid.toString()] ?: return
        if (crate == null) player.openings.clear() else player.openings.remove(crate)
        if (crate == null) player.sinceWin.clear() else player.sinceWin.remove(crate)
        dirty = true
    }

    fun resetPlayerWins(uuid: UUID, crate: String, reward: String) {
        data.players[uuid.toString()]?.wins?.get(crate)?.remove(reward)
        dirty = true
    }

    fun resetGlobalWins(crate: String, reward: String) {
        data.globalWins[crate]?.remove(reward)
        dirty = true
    }

    // ---- openings in flight --------------------------------------------------------------------

    fun begin(uuid: UUID, crate: Crate, reward: Reward) {
        journal.openings[uuid.toString()] = Pending(crate.identifier, reward.identifier)
        write(journalFile, journal)
    }

    fun done(uuid: UUID) {
        if (journal.openings.remove(uuid.toString()) != null) write(journalFile, journal)
    }

    // ---- waiting for the player ----------------------------------------------------------------

    /** Keys for someone who is not online. Written at once: a grant must survive a restart. */
    fun queueKeys(uuid: UUID, name: String, key: String, amount: Int) {
        val player = of(uuid)
        if (player.name.isBlank()) player.name = name
        player.pendingKeys.merge(key, amount, Int::plus)
        dirty = true
        flush()
    }

    /**
     * Hands over everything queued for a player who has just joined. A virtual key can only be
     * credited once the wallet has arrived, so keys that will not go through yet are tried again.
     */
    fun deliver(player: ServerPlayerEntity, attempt: Int = 0) {
        val progress = data.players[player.uuidAsString] ?: return
        if (progress.pendingRewards.isEmpty() && progress.pendingKeys.isEmpty()) return

        for (pending in progress.pendingRewards.toList()) {
            progress.pendingRewards.remove(pending)
            val crate = Store.crates[pending.crate]
            val reward = crate?.rewards?.values?.firstOrNull { it.identifier == pending.reward }
            if (crate != null && reward != null) Openings.award(player, crate, reward)
            else logger.warn("[Pebbles-Crates] ${player.gameProfile.name} was owed '${pending.reward}' from crate '${pending.crate}', which no longer exists")
        }

        val keys = progress.pendingKeys.entries.iterator()
        while (keys.hasNext()) {
            val (id, amount) = keys.next()
            val key = Store.keys[id]
            if (key == null || Keys.give(player, key, amount)) keys.remove()
        }

        dirty = true
        flush()

        if (progress.pendingKeys.isNotEmpty() && attempt < KEY_RETRIES) {
            TickHandler.schedule(KEY_RETRY_TICKS) { if (!player.isDisconnected) deliver(player, attempt + 1) }
        }
    }
}
