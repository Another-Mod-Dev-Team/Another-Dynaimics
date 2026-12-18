package net.unfamily.another_dynamics.duct;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.neoforged.fml.ModList;
import net.unfamily.another_dynamics.AnotherDynamicsMod;

/**
 * Registry of activation codes for gated duct definitions.
 *
 * <p>A {@code declare_duct} JSON may declare an optional top-level {@code activation_code}. While the
 * code is not activated, the {@code unknown_flux} transport kind of that definition is suppressed
 * (registered as a suppressed kind, so placed ducts degrade with the existing fallback behavior and
 * the kind stays unusable).</p>
 *
 * <p>Activation sources:</p>
 * <ol>
 *   <li><b>Java API</b> — any mod may call {@link #requestActivation(String)} (e.g. from its own init).</li>
 *   <li><b>Datapack JSON</b> — files under {@code data/&lt;ns&gt;/load/duct_activation/}:
 *       <pre>{ "code": "...", "mods": ["modid", ...], "mods_logic": "all" | "any" }</pre>
 *       {@code mods} gates whether the entry applies ({@code mods_logic} defaults to {@code "all"}).
 *       Re-evaluated on every datapack reload.</li>
 * </ol>
 *
 * <p>Codes are matched case-insensitively (trimmed). The registry is intentionally global and
 * non-persistent: activation is derived from present mods + datapacks each launch/reload.</p>
 */
public final class DuctActivationRegistry {
    private static final String LOAD_FOLDER = "load/duct_activation";

    /** Codes activated via the Java API this session. */
    private static final Set<String> API_ACTIVATED = new HashSet<>();
    /** Codes activated by datapack JSON entries whose {@code mods} gate currently passes. */
    private static final Set<String> DATAPACK_ACTIVATED = new HashSet<>();

    private DuctActivationRegistry() {}

    /** Public API: activates a code programmatically (case-insensitive). Returns {@code true} if newly activated. */
    public static boolean requestActivation(String code) {
        if (code == null || code.isBlank()) {
            return false;
        }
        return API_ACTIVATED.add(normalize(code));
    }

    /** True when the given code (or null/absent -&gt; always active) is currently activated. */
    public static boolean isActivated(String code) {
        if (code == null || code.isBlank()) {
            return true;
        }
        String n = normalize(code);
        return API_ACTIVATED.contains(n) || DATAPACK_ACTIVATED.contains(n);
    }

    private static String normalize(String code) {
        return code.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Reloads datapack activation JSONs from {@code data/&lt;ns&gt;/load/duct_activation} and rebuilds
     * the datapack-activated set. Called from the duct definition reload pipeline.
     */
    public static void reloadFromDatapack(ResourceManager resourceManager) {
        Set<String> activated = new HashSet<>();
        if (resourceManager != null) {
            Map<ResourceLocation, List<Resource>> stacks =
                    resourceManager.listResourceStacks(LOAD_FOLDER, rl -> rl.getPath().endsWith(".json"));
            for (Map.Entry<ResourceLocation, List<Resource>> entry : stacks.entrySet()) {
                List<Resource> stack = entry.getValue();
                if (stack.isEmpty()) {
                    continue;
                }
                Resource resource = stack.getLast();
                try (var reader =
                        new java.io.InputStreamReader(resource.open(), java.nio.charset.StandardCharsets.UTF_8)) {
                    JsonElement parsed = net.unfamily.another_dynamics.duct.DuctDefinitionLoader.gson().fromJson(
                            reader, JsonElement.class);
                    if (parsed != null && parsed.isJsonObject()) {
                        collect(parsed.getAsJsonObject(), activated);
                    }
                } catch (Exception ex) {
                    AnotherDynamicsMod.LOGGER.error(
                            "Failed to parse duct activation file {}: {}", entry.getKey(), ex.getMessage());
                }
            }
        }
        DATAPACK_ACTIVATED.clear();
        DATAPACK_ACTIVATED.addAll(activated);
        AnotherDynamicsMod.LOGGER.info(
                "Duct activation registry: {} datapack-activated code(s), {} API-activated code(s)",
                DATAPACK_ACTIVATED.size(),
                API_ACTIVATED.size());
    }

    private static void collect(JsonObject o, Set<String> out) {
        if (!o.has("code") || !o.get("code").isJsonPrimitive()) {
            return;
        }
        String code = o.get("code").getAsString();
        if (code == null || code.isBlank()) {
            return;
        }
        if (!modsGatePasses(o)) {
            return;
        }
        out.add(normalize(code));
    }

    /** {@code "mods": [...]} with {@code "mods_logic": "all"|"any"} (default "all"). */
    private static boolean modsGatePasses(JsonObject o) {
        if (!o.has("mods") || !o.get("mods").isJsonArray()) {
            return true;
        }
        List<String> mods = new ArrayList<>();
        for (JsonElement e : o.getAsJsonArray("mods")) {
            if (e.isJsonPrimitive()) {
                String m = e.getAsString();
                if (m != null && !m.isBlank()) {
                    mods.add(m.trim());
                }
            }
        }
        if (mods.isEmpty()) {
            return true;
        }
        boolean all = true;
        if (o.has("mods_logic") && o.get("mods_logic").isJsonPrimitive()) {
            String logic = o.get("mods_logic").getAsString();
            if (logic != null && "any".equalsIgnoreCase(logic.trim())) {
                all = false;
            }
        }
        for (String m : mods) {
            boolean loaded = ModList.get().isLoaded(m.toLowerCase(Locale.ROOT));
            if (all) {
                if (!loaded) {
                    return false;
                }
            } else if (loaded) {
                return true;
            }
        }
        return all;
    }

    /** Test helper: clears all activations. */
    static void clearForTests() {
        API_ACTIVATED.clear();
        DATAPACK_ACTIVATED.clear();
    }
}
