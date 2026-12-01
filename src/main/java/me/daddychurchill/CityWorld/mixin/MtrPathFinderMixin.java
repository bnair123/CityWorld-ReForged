package me.daddychurchill.CityWorld.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import me.daddychurchill.CityWorld.integration.mtr.MtrFastPath;

/**
 * MTR's path finder, answered at once for depot paths (7.4 round 33; see {@link MtrFastPath}). Named by string and
 * {@link Pseudo}, so without MTR (or with an MTR whose class has moved) nothing is applied and nothing fails.
 */
@Pseudo
@Mixin(targets = "org.mtr.core.path.PathFinder", remap = false)
public abstract class MtrPathFinderMixin {
    @Inject(method = "findPath", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void cityworld$shortestPath(CallbackInfoReturnable<Object> cir) {
        Object found = MtrFastPath.find(this);
        if (found != null)
            cir.setReturnValue(found);
    }
}
