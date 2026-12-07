package tech.sethi.pebbles.crates.config

/**
 * The idle particle patterns a crate can draw.
 *
 * [periodTicks] is how often the pattern emits: the two spirals move every tick, the scattered ones
 * would be a smoke screen at that rate. [defaultParticle] null means "whatever `particles.idle` in
 * config.json says", which is what keeps [CROSS_SPIRAL] - the pattern the mod has always drawn -
 * behaving exactly as it did for servers that tuned that value.
 *
 * The order is the order the editor cycles through, so new patterns go after the ones that
 * were already there and [NONE] stays at the end next to "inherit".
 */
enum class ParticleStyle(
    val id: String, val defaultParticle: String?, val periodTicks: Int
) {
    CROSS_SPIRAL("cross-spiral", null, 1),
    SPIRAL("spiral", "minecraft:firework", 1),
    SPARKLE("sparkle", "minecraft:end_rod", 40),
    HEART("heart", "minecraft:heart", 30),
    DOUBLE_HELIX("double-helix", "minecraft:firework", 1),
    ORBIT("orbit", "minecraft:end_rod", 2),
    COLUMN("column", "minecraft:soul_fire_flame", 2),
    ENCHANT("enchant", "minecraft:enchant", 6),
    RAIN("rain", "minecraft:falling_water", 3),
    NONE("none", null, 1);

    companion object {
        val DEFAULT = CROSS_SPIRAL

        fun of(id: String?): ParticleStyle? {
            val trimmed = id?.trim() ?: return null
            return entries.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
        }

        val ids: List<String> get() = entries.map { it.id }
    }
}
