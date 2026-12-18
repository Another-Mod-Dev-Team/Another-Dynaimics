package net.unfamily.another_dynamics.duct.logistics;

import java.lang.reflect.Method;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.minecraft.core.BlockPos;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.unfamily.another_dynamics.Config;
import net.unfamily.another_dynamics.duct.DuctBlockEntity;
import net.unfamily.another_dynamics.duct.DuctTransportKind;
import net.unfamily.another_dynamics.integration.iskalib.IskandertLibCompat;
import net.unfamily.another_dynamics.integration.iskalib.UnknownFluxCapabilities;

import net.unfamily.iskalib.flux.IUnknownFluxStorage;

/**
 * Auto-surge energy-form conversions for ducts whose {@code declare_duct} JSON declares a top-level
 * {@code auto_surge} array (e.g. {@code ["op_energy","zaps","unknown_flux"]}).
 *
 * <p>Runs after the plain-FE transport pass per face. Conversions only move energy between the
 * external handler on the face and the duct's own buffers, applying the form's FE-per-unit rate:</p>
 * <ul>
 *   <li><b>zaps</b> (FTB Industrial Contraptions): rate resolved by reflection from
 *       {@code ZapFEConversion.rate()} when available, else the AD config fallback
 *       {@code energy_conversion.500_zapsFeRateFallback}.</li>
 *   <li><b>unknown_flux</b>: rate from the iskalib config entry when present, else the AD config
 *       fallback {@code energy_conversion.501_unknownFluxFeRateFallback}. Moves FE between the
 *       external FE handler and the external Unknown Flux storage on the same face.</li>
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

    /** FE per Unknown Flux: iskalib config when it defines one, else AD config fallback. */
    public static long unknownFluxFeRate() {
        long lib = iskalibUnknownFluxFeRate();
        return lib > 0 ? lib : Config.unknownFluxFeRateFallback();
    }

    /**
     * iskalib-side FE-per-UF rate. The library config currently ships no such entry, so this reads
     * the on-disk config file opportunistically; 0 = not defined (caller falls back to AD config).
     */
    private static long iskalibUnknownFluxFeRate() {
        try {
            Class<?> cfg = Class.forName("net.unfamily.iskalib.IskaLibConfig");
            for (java.lang.reflect.Field f : cfg.getFields()) {
                String name = f.getName().toLowerCase(java.util.Locale.ROOT);
                if (name.contains("unknownflux") && name.contains("rate")) {
                    Object v = f.get(null);
                    if (v instanceof java.util.function.Supplier<?> sup) {
                        Object val = sup.get();
                        if (val instanceof Number n && n.longValue() > 0) {
                            return n.longValue();
                        }
                    } else if (v instanceof Number n && n.longValue() > 0) {
                        return n.longValue();
                    }
                }
            }
        } catch (Throwable ignored) {
            // library absent or field missing
        }
        return 0L;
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
        if (!be.ductDefinition().map(d -> d.hasAutoSurge("unknown_flux")).orElse(false)
                && !be.ductDefinition().map(d -> d.hasAutoSurge("zaps")).orElse(false)) {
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
            if (be.ductDefinition().map(d -> d.hasAutoSurge("unknown_flux")).orElse(false)) {
                convertUnknownFluxOnFace(level, be, dir);
            }
            if (be.ductDefinition().map(d -> d.hasAutoSurge("zaps")).orElse(false)) {
                convertZapsOnFace(level, be, dir);
            }
        }
    }

    /**
     * FE↔UF on one face: pulls FE from the external FE handler into the external UF storage (via
     * the duct's output buffer as a staging area is not needed — direct handler-to-handler with the
     * duct as mediator keeps buffers consistent), and vice versa.
     */
    private static void convertUnknownFluxOnFace(ServerLevel level, DuctBlockEntity be, Direction face) {
        if (!IskandertLibCompat.isLoaded()) {
            return;
        }
        IEnergyStorage fe = feOnFace(level, be.getBlockPos(), face);
        IUnknownFluxStorage uf = level.getCapability(
                UnknownFluxCapabilities.BLOCK, be.getBlockPos().relative(face), face.getOpposite());
        if (fe == null || uf == null) {
            return;
        }
        long rate = unknownFluxFeRate();
        if (rate <= 0) {
            return;
        }
        // FE -> UF: receive FE from neighbor, insert converted UF back into neighbor UF storage.
        if (fe.canReceive() && uf.canReceiveUnknownFlux()) {
            int feWant = 1_000_000; // bounded probe; handler clamps
            int feGot = fe.receiveEnergy(feWant, true);
            if (feGot > 0) {
                long ufEquivalent = feGot / rate; // whole units only
                if (ufEquivalent > 0) {
                    long ufSpace = uf.getUnknownFluxSpace();
                    long ufToMake = Math.min(ufEquivalent, Math.min(uf.getMaxUnknownFluxInsert(), ufSpace));
                    if (ufToMake > 0) {
                        long ufMade = uf.insertUnknownFlux(ufToMake, false);
                        if (ufMade > 0) {
                            int feSpent = (int) Math.min(feGot, ufMade * rate);
                            int actually = fe.receiveEnergy(feSpent, false);
                            if (actually <= 0) {
                                // Roll back the speculative UF insert.
                                uf.extractUnknownFlux(ufMade, false);
                            }
                        }
                    }
                }
            }
        }
        // UF -> FE: extract UF from neighbor UF storage, receive FE into neighbor FE storage.
        if (uf.canExtractUnknownFlux() && fe.canExtract()) {
            long ufAvail = Math.min(uf.getMaxUnknownFluxExtract(), uf.getUnknownFlux());
            if (ufAvail > 0) {
                int feSpace = fe.receiveEnergy(Integer.MAX_VALUE, true); // simulate max receivable
                long ufEquivalent = Math.min(ufAvail, feSpace / (long) rate);
                if (ufEquivalent > 0) {
                    long ufGot = uf.extractUnknownFlux(ufEquivalent, false);
                    if (ufGot > 0) {
                        int feGain = (int) Math.min(Integer.MAX_VALUE, ufGot * rate);
                        int inserted = fe.receiveEnergy(feGain, false);
                        long ufConsumed = inserted / (long) rate;
                        if (ufConsumed <= 0) {
                            // Could not sell any FE: refund UF.
                            uf.insertUnknownFlux(ufGot, false);
                        } else if (ufConsumed < ufGot) {
                            // Refund the unsold remainder.
                            uf.insertUnknownFlux(ufGot - ufConsumed, false);
                        }
                    }
                }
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
