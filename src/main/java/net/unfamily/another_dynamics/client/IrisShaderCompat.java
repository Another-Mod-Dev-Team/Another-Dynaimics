package net.unfamily.another_dynamics.client;

import java.lang.reflect.Method;
import net.neoforged.fml.ModList;

/**
 * Optional Iris hook. Reflection keeps Dynamics loadable without Iris.
 * Custom beam RenderTypes are not in Iris override lists, so world overlays
 * must switch to a vanilla pipeline Iris already maps.
 */
public final class IrisShaderCompat {
    private static boolean initialized;
    private static Object irisApi;
    private static Method isShaderPackInUse;

    private IrisShaderCompat() {}

    public static boolean isShaderPackInUse() {
        initialize();
        if (irisApi == null || isShaderPackInUse == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(isShaderPackInUse.invoke(irisApi));
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    private static void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;
        if (!ModList.get().isLoaded("iris")) {
            return;
        }
        try {
            Class<?> apiClass = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            irisApi = apiClass.getMethod("getInstance").invoke(null);
            isShaderPackInUse = apiClass.getMethod("isShaderPackInUse");
        } catch (ReflectiveOperationException | LinkageError ignored) {
            irisApi = null;
            isShaderPackInUse = null;
        }
    }
}
