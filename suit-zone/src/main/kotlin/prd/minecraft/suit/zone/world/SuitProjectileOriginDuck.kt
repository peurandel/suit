package prd.minecraft.suit.zone.world

/**
 * Duck interface implemented on `Projectile` via `ZoneProjectileMixin` (`H-11`)
 * to preserve the projectile's spawn/launch origin even when `owner == null`
 * (dispenser-fired arrows/potions, mobs, or offline shooters).
 */
interface SuitProjectileOriginDuck {
    fun suitHasOrigin(): Boolean
    fun suitOriginX(): Double
    fun suitOriginY(): Double
    fun suitOriginZ(): Double
    fun suitOriginDimension(): String?
}
