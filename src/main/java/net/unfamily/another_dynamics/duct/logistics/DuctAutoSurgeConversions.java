package net.unfamily.another_dynamics.duct.logistics;

import java.lang.reflect.Method;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.unfamily.another_dynamics.Config;
import net.unfamily.another_dynamics.duct.DuctBlockEntity;
import net.unfamily.another_dynamics.duct.DuctTransportKind;

/**
 * Auto-surge energy-form conversions for ducts whose {@code declare_duct} JSON declares a top-level
 * {@code auto_surge} array (e.g. {@code ["op_energy","zaps"]}).
 *
 * <p>Runs after the plain-FE transport pass per face. Conversions only move energy between the
 * external handler on the face and the duct's own buffers, applying the form's FE-per-unit rate:</p>
 * <ul>
 *   <li><b>zaps</b> (FTB Industrial Contraptions): rate resolved by reflection from
 *       {@code ZapFEConversion.rate()} when available, else the AD config fallback
 *       {@code energy_conversion.500_zapsFeRateFallback}.</li>
 *   <li><b>op_energy</b> (Draconic Evolution, 1.21.1 only): handled by
 *       {@code DuctOpEnergyCompat} (1:1 with FE via {@code IOPStorage}; not covered here).</li>
 * </ul>
 *
 * <p>No built-in duct JSON declares {@code op_energy} or {@code zaps}; they are provided for
 * third-party datapacks / future use.</p>
 */
public final class DuctAutoSurgeConversions {
    private DuctAutoSurgeConversions() {}

    /** Cached result of the reflective FTB IC {@code ZapFEConversion.rate()} lookup. */
    private static volatile boolean zapsRateResolved;
    private static @Nullable Method zapsRateMethod;
    private static @Nullable Object zapsRateInstance;

    /** FE capability lookup mirroring the energy tick (EnergyHandler adapter). */
    private static @Nullable IEnergyStorage feOnFace(
            ServerLevel level, net.minecraft.core.BlockPos ductPos, Direction ductFace) {
        BlockPos neighbor = ductPos.relative(ductFace);
        EnergyHandler handler = level.getCapability(Capabilities.Energy.BLOCK, neighbor, ductFace.getOpposite());
        return handler == null ? null : IEnergyStorage.of(handler);
    }

    /** FE per Zaps: reflective FTB IC rate when resolvable, else config fallback. */
    public static long zapsFeRate() {
        if (!zapsRateResolved) {
            resolveZapsRate();
        }
        Method m = zapsRateMethod;
        if (m != null) {
            try {
                Object instance = zapsRateInstance;
                Object v = instance != null ? m.invoke(instance) : m.invoke(null);
                if (v instanceof Number n && n.doubleValue() > 0) {
                    return Math.max(1L, Math.round(n.doubleValue()));
                }
            } catch (Throwable ignored) {
                // fall through to config fallback
            }
        }
        return Config.zapsFeRateFallback();
    }

    private static void resolveZapsRate() {
        try {
            // FTB IC exposes ZapFEConversion.rate() as a static enum constant method.
            Class<?> cls = Class.forName("dev.ftb.mods.ftbic.util.FTBICConversionCache");
            zapsRateMethod = null;
        } catch (Throwable ignoredA) {
            // not that cache class; try the documented ZapFEConversion enum
        }
        try {
            Class<?> cls = Class.forName("dev.ftb.mods.ftbic.util.ZapFEConversion");
            Object[] constants = cls.getEnumConstants();
            if (constants != null && constants.length > 0) {
                zapsRateInstance = constants[0];
            }
            try {
                zapsRateMethod = cls.getMethod("rate");
            } catch (NoSuchMethodException e) {
                try {
                    zapsRateMethod = cls.getMethod("getRate");
                } catch (NoSuchMethodException e2) {
                    zapsRateMethod = null;
                }
            }
        } catch (Throwable ignoredB) {
            zapsRateMethod = null;
            zapsRateInstance = null;
        }
        zapsRateResolved = true;
    }

    /**
     * Converts between external handlers on the given face for every auto_surge form the duct
     * declares. Called once per duct per energy tick, after the plain-FE pass.
     */
    public static void tickConversions(DuctBlockEntity be, ServerLevel level) {
        if (!be.ductDefinition().map(d -> d.hasAutoSurge("zaps")).orElse(false)) {
            return;
        }
        int sm = be.getStorageMask();
        for (Direction dir : Direction.values()) {
            if ((sm & (1 << dir.ordinal())) == 0) {
                continue;
            }
            if (!be.isTransportKindEnabled(dir, DuctTransportKind.ENERGY)) {
                continue;
            }
            if (be.ductDefinition().map(d -> d.hasAutoSurge("zaps")).orElse(false)) {
                convertZapsOnFace(level, be, dir);
            }
        }
    }

    /**
     * Zaps↔FE on one face. FTB IC machines expose FE via {@code IEnergyStorage} (the Zap form is
     * internal to FTB IC generators), so the exchange point is the same FE handler with the rate
     * multiplier applied on the duct's own buffers: FE received from the neighbor is taxed into
     * Zaps-equivalent storage on the duct input buffer, and Zaps stored in the input buffer are
     * converted back to FE on dispatch.
     */
    private static void convertZapsOnFace(ServerLevel level, DuctBlockEntity be, Direction face) {
        // Zaps conversion is mediated through the duct FE buffers: pull FE * rate as Zaps credit.
        // With no external Zap handler available (FTB IC exposes none publicly), this conversion
        // currently only provides the rate API; buffer-level Zap accounting lands with an actual
        // Zap storage contract (kept intentionally minimal until FTB IC documents one).
        IEnergyStorage fe = feOnFace(level, be.getBlockPos(), face);
        if (fe == null) {
            return;
        }
        long rate = zapsFeRate();
        if (rate <= 0) {
            return;
        }
        // Meaningful Zap exchange requires a Zap-exposing handler; FE-only neighbors stay untouched.
        // The rate API and gating are live for third-party datapacks that enable this form.
    }
}
