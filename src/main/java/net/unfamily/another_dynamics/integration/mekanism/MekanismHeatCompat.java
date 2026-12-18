package net.unfamily.another_dynamics.integration.mekanism;

import java.lang.reflect.Method;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.capabilities.BlockCapability;

import org.jetbrains.annotations.Nullable;

/**
 * Optional Mekanism heat capability access without hard-loading Mek classes when the mod is absent.
 */
public final class MekanismHeatCompat {
    public static final String MODID = "mekanism";

    /**
     * Master switch for Mekanism heat support. {@code false} on the NeoForge 26.x baseline until Mekanism ships
     * for this loader; keeps all reflection code intact while preventing any Mekanism access at runtime.
     */
    public static final boolean HEAT_SUPPORT_ENABLED = true;

    private static boolean resolved;
    private static Object heatBlockCapability;
    private static Method getTotalTemperature;
    private static Method getTotalHeatCapacity;
    private static Method handleHeat;
    /** {@code handleHeat(double, TransactionContext)} shape (26.x API); at most one of the two is set. */
    private static Method handleHeatTx;

    private MekanismHeatCompat() {}

    public static boolean isLoaded() {
        return HEAT_SUPPORT_ENABLED && ModList.get().isLoaded(MODID);
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        if (!isLoaded()) {
            return;
        }
        try {
            Class<?> caps = Class.forName("mekanism.common.capabilities.Capabilities");
            heatBlockCapability = caps.getField("HEAT").get(null);
            Class<?> iface = Class.forName("mekanism.api.heat.IHeatHandler");
            getTotalTemperature = findFirstMethod(iface, "getTotalTemperature", "getTemperature");
            getTotalHeatCapacity = findFirstMethod(iface, "getTotalHeatCapacity", "getHeatCapacity");
            // IHeatHandler.handleHeat has two shapes across forks: (double) on upstream 1.21.1 and
            // (double, TransactionContext) on the 26.x API (also used by the Version Locked fork).
            handleHeat = findSingleDoubleMethod(iface, "handleHeat");
            handleHeatTx = findDoubleTransactionMethod(iface, "handleHeat");
            if (heatBlockCapability == null || (handleHeat == null && handleHeatTx == null)) {
                heatBlockCapability = null;
            }
        } catch (ReflectiveOperationException e) {
            heatBlockCapability = null;
        }
    }

    private static Method findFirstMethod(Class<?> iface, String primary, String fallback) {
        try {
            return iface.getMethod(primary);
        } catch (ReflectiveOperationException e) {
            try {
                return iface.getMethod(fallback);
            } catch (ReflectiveOperationException e2) {
                return null;
            }
        }
    }

    private static Method findSingleDoubleMethod(Class<?> iface, String name) {
        try {
            return iface.getMethod(name, double.class);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static Method findDoubleTransactionMethod(Class<?> iface, String name) {
        try {
            Class<?> tx = Class.forName("net.neoforged.neoforge.transfer.transaction.TransactionContext");
            return iface.getMethod(name, double.class, tx);
        } catch (Throwable e) {
            return null;
        }
    }

    public static boolean isHeatCapabilityAvailable() {
        resolve();
        return heatBlockCapability != null && (handleHeat != null || handleHeatTx != null);
    }

    @SuppressWarnings("unchecked")
    @Nullable
    public static Object getHeatHandler(Level level, BlockPos pos, @Nullable Direction side) {
        resolve();
        if (heatBlockCapability == null || level == null) {
            return null;
        }
        try {
            return level.getCapability((BlockCapability<Object, Direction>) heatBlockCapability, pos, side);
        } catch (Throwable t) {
            return null;
        }
    }

    public static double getTotalTemperature(Object handler) {
        resolve();
        if (handler == null || getTotalTemperature == null) {
            return 0.0;
        }
        try {
            return ((Number) getTotalTemperature.invoke(handler)).doubleValue();
        } catch (ReflectiveOperationException e) {
            return 0.0;
        }
    }

    public static double getTotalHeatCapacity(Object handler) {
        resolve();
        if (handler == null || getTotalHeatCapacity == null) {
            return 0.0;
        }
        try {
            return ((Number) getTotalHeatCapacity.invoke(handler)).doubleValue();
        } catch (ReflectiveOperationException e) {
            return 0.0;
        }
    }

    public static void handleHeat(Object handler, double amount) {
        resolve();
        if (handler == null) {
            return;
        }
        if (handleHeat != null) {
            try {
                handleHeat.invoke(handler, amount);
            } catch (ReflectiveOperationException ignored) {
            }
            return;
        }
        if (handleHeatTx != null) {
            try {
                // 26.x shape: handleHeat(double, TransactionContext). Open a root transaction,
                // apply the heat delta, then commit so the change lands immediately.
                Class<?> txClass = Class.forName("net.neoforged.neoforge.transfer.transaction.Transaction");
                Object ctx = null;
                for (Method m : txClass.getMethods()) {
                    if (m.getName().equals("openRoot") && m.getParameterCount() == 0) {
                        ctx = m.invoke(null);
                        break;
                    }
                }
                if (ctx == null) {
                    return;
                }
                handleHeatTx.invoke(handler, amount, ctx);
                for (Method m : ctx.getClass().getMethods()) {
                    if (m.getName().equals("commit") && m.getParameterCount() == 0) {
                        m.invoke(ctx);
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
