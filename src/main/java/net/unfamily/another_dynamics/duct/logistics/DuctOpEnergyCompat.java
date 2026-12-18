package net.unfamily.another_dynamics.duct.logistics;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.unfamily.another_dynamics.duct.DuctBlockEntity;
import net.unfamily.another_dynamics.duct.DuctFaceLanes;
import net.unfamily.another_dynamics.duct.DuctTransportKind;
import net.unfamily.another_dynamics.duct.module.DuctModuleEffects;

/**
 * OP Energy (Draconic Evolution / Brandons Core) soft integration for auto_surge {@code "op_energy"}.
 *
 * <p>Active only when the duct declares {@code auto_surge} containing {@code op_energy}. The external
 * storage on the face is probed as a Brandons Core {@code IOPStorage} through the
 * {@code CapabilityOP.BLOCK} capability (reflectively, so AD never hard-links the mod); when the
 * neighbor does not expose it, the plain FE handler is used as fallback. Conversion rate is 1:1
 * (OP units map 1:1 onto FE into the duct buffers).</p>
 */
public final class DuctOpEnergyCompat {
    private DuctOpEnergyCompat() {}

    /** 1:1 OP↔FE; named constant for documentation and future datapack-tunable rates. */
    private static final long OP_FE_RATE = 1L;

    private static volatile boolean probed;
    @Nullable
    private static volatile Class<?> opCapabilityClass;

    private static void probe() {
        if (probed) {
            return;
        }
        synchronized (DuctOpEnergyCompat.class) {
            if (probed) {
                return;
            }
            try {
                opCapabilityClass = Class.forName("com.brandon3055.brandonscore.capability.CapabilityOP");
            } catch (Throwable t) {
                opCapabilityClass = null;
            }
            probed = true;
        }
    }

    /** True when Brandons Core is on the classpath (capability class resolved). */
    public static boolean isAvailable() {
        probe();
        return opCapabilityClass != null;
    }

    /**
     * Pulls OP from the external storage on the face into the duct FE input buffer (1:1). Prefers
     * the reflective IOPStorage path (long-based {@code extractOP}); falls back to plain FE.
     */
    static void convertOpEnergyOnFace(ServerLevel level, DuctBlockEntity be, Direction face) {
        if (!isAvailable()) {
            return;
        }
        if (!be.isTransportKindEnabled(face, DuctTransportKind.ENERGY)) {
            return;
        }
        DuctFaceLanes lanes = be.getFaceLanes(face);
        long cap = DuctModuleEffects.effectiveEnergyInputBufferCapFe(be, face, be.energyTransportSpec());
        long stored = Math.max(0L, lanes.energyInputBufferFe);
        long free = Math.max(0L, cap - stored);
        if (free <= 0L) {
            return;
        }
        int want = (int) Math.min(
                free, DuctModuleEffects.effectiveEnergyExtractPerAction(be, face, be.energyTransportSpec()));
        if (want <= 0) {
            return;
        }

        // 1) Reflective IOPStorage probe on the neighbor.
        Object opStorage = resolveOpStorage(level, be.getBlockPos(), face);
        if (opStorage != null) {
            try {
                Method canExtract = opStorage.getClass().getMethod("canExtract");
                Method extractOp = findMethod(opStorage.getClass(), "extractOP");
                if (canExtract.invoke(opStorage).equals(Boolean.TRUE) && extractOp != null) {
                    long canPull = (Long) extractOp.invoke(opStorage, (long) want, true);
                    if (canPull > 0L) {
                        long got = (Long) extractOp.invoke(opStorage, canPull, false);
                        if (got > 0L) {
                            lanes.energyInputBufferFe = stored + got * OP_FE_RATE;
                            be.setChanged();
                            return;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // fall through to FE fallback
            }
        }

        // 2) Plain FE fallback (Brandons Core storages also expose FE; 1:1).
        IEnergyStorage fe =
                level.getCapability(Capabilities.EnergyStorage.BLOCK, be.getBlockPos().relative(face), face.getOpposite());
        if (fe != null && fe.canExtract()) {
            int canPull = fe.extractEnergy(want, true);
            if (canPull > 0) {
                int got = fe.extractEnergy(canPull, false);
                if (got > 0) {
                    lanes.energyInputBufferFe = stored + got * OP_FE_RATE;
                    be.setChanged();
                }
            }
        }
    }

    private static @Nullable Object resolveOpStorage(ServerLevel level, BlockPos ductPos, Direction face) {
        try {
            Class<?> cls = opCapabilityClass;
            if (cls == null) {
                return null;
            }
            Field f = cls.getField("BLOCK");
            Object cap = f.get(null);
            Method get = cap.getClass().getMethod(
                    "get", net.minecraft.world.level.Level.class, BlockPos.class, Object.class);
            return get.invoke(cap, level, ductPos.relative(face), face.getOpposite());
        } catch (Throwable t) {
            return null;
        }
    }

    private static @Nullable Method findMethod(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (m.getName().equals(name)
                    && m.getParameterCount() == 2
                    && m.getParameterTypes()[0] == long.class
                    && m.getParameterTypes()[1] == boolean.class) {
                return m;
            }
        }
        return null;
    }
}
