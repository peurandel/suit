package prd.minecraft.suit.zone.mixin;

import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileDeflection;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import net.minecraft.world.phys.HitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import prd.minecraft.suit.zone.world.SuitProjectileOriginDuck;
import prd.minecraft.suit.zone.world.ZoneBoundaryGuard;

/**
 * Intercepts ALL projectiles (`AbstractArrow`, `ThrownTrident`, `Fireball`, `WitherSkull`, `WindCharge`,
 * `ThrownSplashPotion`, `Snowball`, `FishingHook`, etc.) at the non-overridden dispatch point
 * `Projectile.hitTargetOrDeflectSelf(HitResult)` BEFORE any subclass `onHit`/`onHitEntity`/`onHitBlock` executes
 * (`C-2`, `H-10`, `H-11`, `INV-ZONE-001`, Protoss Shield absorption), and records launch origin for ownerless shots.
 */
@Mixin(Projectile.class)
public abstract class ZoneProjectileMixin implements SuitProjectileOriginDuck {
    @Unique
    private boolean suitOriginRecorded = false;

    @Unique
    private double suitRecordedOriginX = 0.0;

    @Unique
    private double suitRecordedOriginY = 0.0;

    @Unique
    private double suitRecordedOriginZ = 0.0;

    @Unique
    private String suitRecordedOriginDim = null;

    @Override
    public boolean suitHasOrigin() {
        return this.suitOriginRecorded;
    }

    @Override
    public double suitOriginX() {
        return this.suitRecordedOriginX;
    }

    @Override
    public double suitOriginY() {
        return this.suitRecordedOriginY;
    }

    @Override
    public double suitOriginZ() {
        return this.suitRecordedOriginZ;
    }

    @Override
    public String suitOriginDimension() {
        return this.suitRecordedOriginDim;
    }

    @Unique
    private void suitCaptureOriginIfNeeded() {
        if (!this.suitOriginRecorded) {
            Projectile self = (Projectile) (Object) this;
            this.suitRecordedOriginX = self.getX();
            this.suitRecordedOriginY = self.getY();
            this.suitRecordedOriginZ = self.getZ();
            this.suitRecordedOriginDim = self.level().dimension().identifier().toString();
            this.suitOriginRecorded = true;
        }
    }

    @Inject(method = "shoot", at = @At("HEAD"))
    private void suitRecordOriginOnShoot(
        double xd,
        double yd,
        double zd,
        float velocity,
        float inaccuracy,
        CallbackInfo ci
    ) {
        suitCaptureOriginIfNeeded();
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void suitRecordOriginOnFirstTick(CallbackInfo ci) {
        suitCaptureOriginIfNeeded();
    }

    @Inject(method = "hitTargetOrDeflectSelf", at = @At("HEAD"), cancellable = true)
    private void suitBlockProtectedProjectileImpact(
        HitResult hitResult,
        CallbackInfoReturnable<ProjectileDeflection> cir
    ) {
        Projectile self = (Projectile) (Object) this;
        // ThrownEnderpearl is handled by ZoneTeleportMixin with dedicated teleport policy
        if (self instanceof ThrownEnderpearl) {
            return;
        }
        if (!ZoneBoundaryGuard.allowProjectileImpact(self, hitResult)) {
            ZoneBoundaryGuard.handleBlockedProjectileHit(self);
            cir.setReturnValue(ProjectileDeflection.NONE);
        }
    }
}
