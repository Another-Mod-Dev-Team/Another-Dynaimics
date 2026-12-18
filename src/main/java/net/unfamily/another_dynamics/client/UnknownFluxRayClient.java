package net.unfamily.another_dynamics.client;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.unfamily.another_dynamics.network.UnknownFluxRayPathPayload;

/**
 * Client handler for Unknown Flux path packets. Renders translucent beams via
 * {@link DuctRayRenderer} (payload now carries the tint from the duct spec); the legacy
 * {@code iska_lib:unknown_flux_hit} particle spawn has been removed along with the render-style
 * config (beams are the only style).
 */
public final class UnknownFluxRayClient {
    private UnknownFluxRayClient() {}

    public static void handlePath(UnknownFluxRayPathPayload payload) {
        Minecraft mc = Minecraft.getInstance();
        Level level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        if (net.unfamily.another_dynamics.duct.DuctOpaqueRendering.playerAllOpaque(mc.player)) {
            return;
        }
        List<BlockPos> path = payload.ductPath();
        if (path == null || path.isEmpty()) {
            return;
        }
        if (path.stream().allMatch(p -> {
            var be = level.getBlockEntity(p);
            return be instanceof net.unfamily.another_dynamics.duct.DuctBlockEntity duct
                    && duct.isNetworkOpaqueRendering();
        })) {
            return;
        }
        DuctRayRenderer.addUnknownFluxRay(payload);
    }
}
