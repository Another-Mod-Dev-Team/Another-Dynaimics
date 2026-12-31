package net.unfamily.another_dynamics.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent.Stage;

import net.unfamily.another_dynamics.client.transit.DuctTransitPathGeometry;
import net.unfamily.another_dynamics.network.EnergyRayPathPayload;
import net.unfamily.another_dynamics.network.UnknownFluxRayPathPayload;

/**
 * Client renderer for energy/heat/Unknown Flux path rays as translucent tubes. Rays sent by
 * different machines that share duct lines are merged: every canonical axis-aligned segment
 * (order-independent endpoint pair) is drawn at most once with the fade alpha and tint of its
 * freshest sender, and every junction point (corner or T/Y branch) gets a flush junction box
 * with faces skipped toward each incident segment. Shared lines therefore never double-blend,
 * fewer quads are emitted, and the whole visual reads as one branching beam network.
 */
public final class DuctRayRenderer {
    /**
     * Custom translucent QUADS beam type: LEQUAL depth test without depth-write and no cull,
     * deliberately without the debug {@code VIEW_OFFSET_Z_LAYERING} so beams render inside the
     * duct bore instead of floating above the duct wall.
     */
    private static final RenderType BEAM = RenderType.create(
        "another_dynamics_duct_beam",
        DefaultVertexFormat.POSITION_COLOR,
        VertexFormat.Mode.QUADS,
        1536,
        false,
        true,
        RenderType.CompositeState.builder()
            .setShaderState(RenderStateShard.POSITION_COLOR_SHADER)
            .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
            .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
            .setCullState(RenderStateShard.NO_CULL)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE)
            .createCompositeState(false)
    );

    /** Ticks during which an expiring ray fades out; full alpha before that (anti-flicker). */
    private static final int RAY_FADE_TICKS = 5;
    /** Full beam tube thickness in blocks (square section; flush junctions trim tubes by half). */
    private static final float BEAM_THICKNESS = 0.20f;
    /** Burst cube scale relative to the tube half-thickness (single-point paths only). */
    private static final float BURST_SCALE = 1.2f;
    /** Alpha multiplier relative to the payload alpha, so beams stay subtle. */
    private static final float BEAM_ALPHA_SCALE = 0.55f;
    /** Hard cap on simultaneous rays to avoid unbounded growth under pathological traffic. */
    private static final int MAX_RAYS = 256;

    private static final Map<Long, RayEntry> RAYS = new ConcurrentHashMap<>();
    private static volatile boolean registered;

    private DuctRayRenderer() {}

    /** Idempotent registration on the NeoForge game bus (client only). */
    public static synchronized void registerIfNeeded() {
        if (registered) {
            return;
        }
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.register(DuctRayRenderer.class);
        registered = true;
    }

    /** Adds a beam from an energy/heat path payload (argb carried in the payload). */
    public static void addEnergyRay(EnergyRayPathPayload payload) {
        addRay(payload.ductPath(), payload.sourceAttachFace(), payload.destAttachFace(), payload.argb());
    }

    /** Adds a beam from an Unknown Flux path payload (argb carried in the payload). */
    public static void addUnknownFluxRay(UnknownFluxRayPathPayload payload) {
        addRay(payload.ductPath(), payload.sourceAttachFace(), payload.destAttachFace(), payload.argb());
    }

    private static void addRay(
            List<net.minecraft.core.BlockPos> path,
            net.minecraft.core.Direction sourceAttachFace,
            net.minecraft.core.Direction destAttachFace,
            int argb) {
        if (!net.unfamily.another_dynamics.Config.rayRenderEnabled()) {
            // TTL 0: ray rendering disabled, drop incoming rays and clear leftovers.
            RAYS.clear();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || path == null || path.isEmpty()) {
            return;
        }
        DuctTransitPathGeometry.OrthogonalTransitPath ortho =
                DuctTransitPathGeometry.buildOrthogonalTransitPath(
                        path, path.getFirst(), sourceAttachFace, destAttachFace);
        Vec3[] pts = ortho.points();
        if (pts.length == 0) {
            return;
        }
        long key = rayKey(pts);
        long expire = mc.level.getGameTime() + net.unfamily.another_dynamics.Config.rayTtlTicks();
        RAYS.put(key, new RayEntry(pts, argb, expire));
        if (RAYS.size() > MAX_RAYS) {
            // Drop the soonest-expiring half to bound memory.
            List<Map.Entry<Long, RayEntry>> sorted = new ArrayList<>(RAYS.entrySet());
            sorted.sort(java.util.Comparator.comparingLong(e -> e.getValue().expireGameTime()));
            int drop = RAYS.size() / 2;
            for (int i = 0; i < drop; i++) {
                RAYS.remove(sorted.get(i).getKey());
            }
        }
    }

    private static long rayKey(Vec3[] pts) {
        Vec3 a = pts[0];
        Vec3 b = pts[pts.length - 1];
        long h = 1469598103934665603L;
        h = hashMix(h, Double.doubleToLongBits(a.x));
        h = hashMix(h, Double.doubleToLongBits(a.y));
        h = hashMix(h, Double.doubleToLongBits(a.z));
        h = hashMix(h, Double.doubleToLongBits(b.x));
        h = hashMix(h, Double.doubleToLongBits(b.y));
        h = hashMix(h, Double.doubleToLongBits(b.z));
        h = hashMix(h, pts.length);
        return h;
    }

    private static long hashMix(long h, long v) {
        h ^= v;
        return h * 1099511628211L;
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() != Stage.AFTER_TRANSLUCENT_BLOCKS) {
            return;
        }
        if (RAYS.isEmpty() || !net.unfamily.another_dynamics.Config.rayRenderEnabled()) {
            RAYS.clear();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        long now = mc.level.getGameTime();
        Iterator<Map.Entry<Long, RayEntry>> it = RAYS.entrySet().iterator();
        List<RayEntry> live = new ArrayList<>();
        while (it.hasNext()) {
            RayEntry e = it.next().getValue();
            if (e.expireGameTime() <= now) {
                it.remove();
            } else {
                live.add(e);
            }
        }
        if (live.isEmpty()) {
            return;
        }

        Vec3 cam = event.getCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        PoseStack.Pose pose = poseStack.last();

        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        // Custom QUADS beam type: depth-tested without depth write or cull, so every tube wall
        // stays visible and translucent faces do not occlude each other. Iris 1.21.1 overrides
        // GameRenderer.getPositionColorShader(), so this POSITION_COLOR type is already shaded.
        // Vanilla lightning() is a poor fallback: it culls back faces, writes depth, and draws
        // into the weather target.
        RenderType beamType = BEAM;
        VertexConsumer consumer = buffers.getBuffer(beamType);
        // Half thickness of the square section, derived from the fixed beam thickness constant.
        float h = BEAM_THICKNESS / 2.0f;

        try {
            drawMerged(pose, consumer, live, now, h);
            buffers.endBatch(beamType);
        } catch (Throwable ignored) {
            // Shader-pack pipelines can reject overlay draws; never crash the client.
        } finally {
            poseStack.popPose();
        }
    }

    // ------------------------------------------------------------------
    // Overlap merge. Rays sharing duct lines are unified per canonical segment: each
    // order-independent segment keeps the freshest sender expiry and tint; tubes are drawn once
    // per segment with that fade alpha. Junction points (corners and T/Y branches) get a flush
    // box whose faces are skipped toward every incident segment, so 2+ machines feeding the same
    // line produce one branching beam without double blending or duplicated geometry.
    // ------------------------------------------------------------------

    /** One canonical merged segment: freshest sender expiry + full ARGB. */
    private static final class Seg {
        final Vec3 a;
        final Vec3 b;
        long expire;
        int argb;

        Seg(Vec3 a, Vec3 b, long expire, int argb) {
            this.a = a;
            this.b = b;
            this.expire = expire;
            this.argb = argb;
        }
    }

    /** Junction point: incident segment count + skipped faces + freshest incident ARGB. */
    private static final class Junc {
        final Vec3 p;
        int count;
        int skipMask;
        long expire;
        int argb = 0xFFFFFFFF;
        Vec3 neighbor;

        Junc(Vec3 p) {
            this.p = p;
        }
    }

    /** Single-point ray (burst substitute). */
    private record Burst(Vec3 p, int argb, long expire) {}

    /**
     * Draws all live rays merged: phase 1 builds canonical segments + junction points; phase 2
     * emits one trimmed tube per segment; phase 3 emits junction boxes (2+ incident segments),
     * end caps (free ends) and single-point bursts.
     */
    private static void drawMerged(
            PoseStack.Pose pose, VertexConsumer consumer, List<RayEntry> live, long now, float h) {
        Map<Long, Seg> segs = new HashMap<>();
        Map<Long, Junc> juncs = new HashMap<>();
        List<Burst> bursts = new ArrayList<>();

        // Phase 1: canonical merge.
        for (RayEntry ray : live) {
            Vec3[] pts = ray.points();
            if (pts.length == 1) {
                bursts.add(new Burst(pts[0], ray.argb(), ray.expireGameTime()));
                continue;
            }
            for (int i = 0; i + 1 < pts.length; i++) {
                long key = segKey(pts[i], pts[i + 1]);
                Seg s = segs.get(key);
                if (s == null) {
                    segs.put(key, new Seg(pts[i], pts[i + 1], ray.expireGameTime(), ray.argb()));
                } else if (ray.expireGameTime() > s.expire) {
                    s.expire = ray.expireGameTime();
                    s.argb = ray.argb();
                }
                trackJunction(juncs, pts[i], pts[i + 1], ray);
                trackJunction(juncs, pts[i + 1], pts[i], ray);
            }
        }

        // Phase 2: one tube per canonical segment, trimmed where it meets a junction box.
        for (Seg s : segs.values()) {
            float alpha = fadeAlpha(s.expire, s.argb, now);
            if (alpha <= 0.01f) {
                continue;
            }
            float r = ((s.argb >> 16) & 0xFF) / 255.0f;
            float g = ((s.argb >> 8) & 0xFF) / 255.0f;
            float b = (s.argb & 0xFF) / 255.0f;
            Junc ja = juncs.get(pointKey(s.a));
            Junc jb = juncs.get(pointKey(s.b));
            drawTube(pose, consumer, s.a, s.b, h, ja != null && ja.count >= 2, jb != null && jb.count >= 2, r, g, b, alpha);
        }

        // Phase 3: junction boxes at branch/corner points, end caps at free ends, bursts.
        for (Junc j : juncs.values()) {
            if (j.count >= 2) {
                float alpha = fadeAlpha(j.expire, j.argb, now);
                if (alpha <= 0.01f) {
                    continue;
                }
                float r = ((j.argb >> 16) & 0xFF) / 255.0f;
                float g = ((j.argb >> 8) & 0xFF) / 255.0f;
                float b = (j.argb & 0xFF) / 255.0f;
                drawBoxFaces(pose, consumer, j.p, h, j.skipMask, r, g, b, alpha);
            } else if (j.count == 1 && j.neighbor != null) {
                float alpha = fadeAlpha(j.expire, j.argb, now);
                if (alpha <= 0.01f) {
                    continue;
                }
                float r = ((j.argb >> 16) & 0xFF) / 255.0f;
                float g = ((j.argb >> 8) & 0xFF) / 255.0f;
                float b = (j.argb & 0xFF) / 255.0f;
                drawEndCap(pose, consumer, j.p, j.neighbor, h, r, g, b, alpha);
            }
        }
        for (Burst burst : bursts) {
            float alpha = fadeAlpha(burst.expire(), burst.argb(), now);
            if (alpha <= 0.01f) {
                continue;
            }
            float r = ((burst.argb() >> 16) & 0xFF) / 255.0f;
            float g = ((burst.argb() >> 8) & 0xFF) / 255.0f;
            float b = (burst.argb() & 0xFF) / 255.0f;
            drawFilledCube(pose, consumer, burst.p(), h * BURST_SCALE, r, g, b, alpha);
        }
    }

    /** Registers one incident segment end at {@code at} (toward {@code other}) on the junction map. */
    private static void trackJunction(Map<Long, Junc> juncs, Vec3 at, Vec3 other, RayEntry ray) {
        Junc j = juncs.computeIfAbsent(pointKey(at), k -> new Junc(at));
        j.count++;
        int bit = faceBitToward(at, other);
        if (bit >= 0) {
            j.skipMask |= 1 << bit;
        }
        j.neighbor = other;
        if (ray.expireGameTime() > j.expire) {
            j.expire = ray.expireGameTime();
            j.argb = ray.argb();
        }
    }

    /** Payload alpha byte x global beam scale x anti-flicker fade for a ray expiring at {@code expire}. */
    private static float fadeAlpha(long expire, int argb, long now) {
        float payload = ((argb >>> 24) & 0xFF) / 255.0f;
        float fade = Mth.clamp((expire - now) / (float) RAY_FADE_TICKS, 0.0f, 1.0f);
        return payload * BEAM_ALPHA_SCALE * fade;
    }

    /** Canonical key for an undirected segment (endpoint order-independent). */
    private static long segKey(Vec3 p, Vec3 q) {
        Vec3 a = p;
        Vec3 b = q;
        if (b.x < a.x || (b.x == a.x && b.y < a.y) || (b.x == a.x && b.y == a.y && b.z < a.z)) {
            a = q;
            b = p;
        }
        long h = 1469598103934665603L;
        h = hashMix(h, Double.doubleToLongBits(a.x));
        h = hashMix(h, Double.doubleToLongBits(a.y));
        h = hashMix(h, Double.doubleToLongBits(a.z));
        h = hashMix(h, Double.doubleToLongBits(b.x));
        h = hashMix(h, Double.doubleToLongBits(b.y));
        h = hashMix(h, Double.doubleToLongBits(b.z));
        return h;
    }

    /** Canonical key for an endpoint (exact coordinates). */
    private static long pointKey(Vec3 p) {
        long h = 1469598103934665603L;
        h = hashMix(h, Double.doubleToLongBits(p.x));
        h = hashMix(h, Double.doubleToLongBits(p.y));
        h = hashMix(h, Double.doubleToLongBits(p.z));
        return h;
    }

    /** Face bit (0..5) of the box side at {@code at} pointing toward {@code from}. */
    private static int faceBitToward(Vec3 at, Vec3 from) {
        int axis = segmentAxis(at, from);
        if (axis < 0) {
            return -1;
        }
        double d = axis == 0 ? from.x - at.x : axis == 1 ? from.y - at.y : from.z - at.z;
        boolean positive = d > 0;
        // Bit order: 0=-X, 1=+X, 2=-Y, 3=+Y, 4=-Z, 5=+Z.
        return switch (axis) {
            case 0 -> positive ? 1 : 0;
            case 1 -> positive ? 3 : 2;
            default -> positive ? 5 : 4;
        };
    }

    /** Sign of the component along {@code axis} of the direction {@code from -> to} (+1 / -1 / 0). */
    private static float axisSign(Vec3 from, Vec3 to, int axis) {
        double d = axis == 0 ? to.x - from.x : axis == 1 ? to.y - from.y : to.z - from.z;
        return d > 0 ? 1.0f : d < 0 ? -1.0f : 0.0f;
    }

    /**
     * Square-section tube between two points: 4 fixed side faces built from the two axes
     * perpendicular to the segment axis. When {@code trimStart}/{@code trimEnd} is set the tube
     * is shortened by exactly {@code h} on its axis at that end so the end plane coincides with
     * the junction box face (thicker beam = proportionally deeper cut).
     */
    private static void drawTube(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 va, Vec3 vb,
            float h, boolean trimStart, boolean trimEnd,
            float red, float green, float blue, float alpha) {
        int axis = segmentAxis(va, vb);
        if (axis < 0) {
            return;
        }
        double len = axis == 0
                ? Math.abs(vb.x - va.x)
                : axis == 1 ? Math.abs(vb.y - va.y) : Math.abs(vb.z - va.z);
        float trim = Math.min(h, (float) (len / 2.0));
        float s0 = trimStart ? trim : 0.0f;
        float s1 = trimEnd ? trim : 0.0f;
        // Trim along the direction of travel so trimmed ends meet the box faces.
        float sign = axisSign(va, vb, axis);
        float dx0 = (float) va.x + (axis == 0 ? sign * s0 : 0.0f);
        float dy0 = (float) va.y + (axis == 1 ? sign * s0 : 0.0f);
        float dz0 = (float) va.z + (axis == 2 ? sign * s0 : 0.0f);
        float dx1 = (float) vb.x - (axis == 0 ? sign * s1 : 0.0f);
        float dy1 = (float) vb.y - (axis == 1 ? sign * s1 : 0.0f);
        float dz1 = (float) vb.z - (axis == 2 ? sign * s1 : 0.0f);
        switch (axis) {
            case 0 -> {
                // X-aligned: cross-section offsets on Y/Z.
                float py = dy0 - h;
                float my = dy0 + h;
                float pz = dz0 - h;
                float mz = dz0 + h;
                // Faces perpendicular to Y (top/bottom), spanning full Z width.
                addQuad(pose, consumer, dx0, py, pz, dx1, py, pz, dx1, py, mz, dx0, py, mz, red, green, blue, alpha);
                addQuad(pose, consumer, dx0, my, pz, dx1, my, pz, dx1, my, mz, dx0, my, mz, red, green, blue, alpha);
                // Faces perpendicular to Z (sides), spanning full Y width.
                addQuad(pose, consumer, dx0, py, pz, dx1, py, pz, dx1, my, pz, dx0, my, pz, red, green, blue, alpha);
                addQuad(pose, consumer, dx0, py, mz, dx1, py, mz, dx1, my, mz, dx0, my, mz, red, green, blue, alpha);
            }
            case 1 -> {
                // Y-aligned: cross-section offsets on X/Z.
                float px = dx0 - h;
                float mx = dx0 + h;
                float pz = dz0 - h;
                float mz = dz0 + h;
                // Faces perpendicular to X, spanning full Z width.
                addQuad(pose, consumer, px, dy0, pz, px, dy1, pz, px, dy1, mz, px, dy0, mz, red, green, blue, alpha);
                addQuad(pose, consumer, mx, dy0, pz, mx, dy1, pz, mx, dy1, mz, mx, dy0, mz, red, green, blue, alpha);
                // Faces perpendicular to Z, spanning full X width along the tube.
                addQuad(pose, consumer, px, dy0, pz, mx, dy0, pz, mx, dy1, pz, px, dy1, pz, red, green, blue, alpha);
                addQuad(pose, consumer, px, dy0, mz, px, dy1, mz, mx, dy1, mz, mx, dy0, mz, red, green, blue, alpha);
            }
            default -> {
                // Z-aligned: cross-section offsets on X/Y.
                float px = dx0 - h;
                float mx = dx0 + h;
                float py = dy0 - h;
                float my = dy0 + h;
                // Faces perpendicular to X, spanning full Y width.
                addQuad(pose, consumer, px, py, dz0, px, py, dz1, px, my, dz1, px, my, dz0, red, green, blue, alpha);
                addQuad(pose, consumer, mx, py, dz0, mx, py, dz1, mx, my, dz1, mx, my, dz0, red, green, blue, alpha);
                // Faces perpendicular to Y, spanning full X width.
                addQuad(pose, consumer, px, py, dz0, mx, py, dz0, mx, py, dz1, px, py, dz1, red, green, blue, alpha);
                addQuad(pose, consumer, px, my, dz0, mx, my, dz0, mx, my, dz1, px, my, dz1, red, green, blue, alpha);
            }
        }
    }

    /** Axis index (0=X, 1=Y, 2=Z) of an axis-aligned segment, or -1 when degenerate. */
    private static int segmentAxis(Vec3 va, Vec3 vb) {
        double dx = Math.abs(vb.x - va.x);
        double dy = Math.abs(vb.y - va.y);
        double dz = Math.abs(vb.z - va.z);
        if (dx >= dy && dx >= dz) {
            return dx > 1.0e-4 ? 0 : -1;
        }
        if (dy >= dz) {
            return dy > 1.0e-4 ? 1 : -1;
        }
        return dz > 1.0e-4 ? 2 : -1;
    }

    /**
     * Axis-aligned box at {@code c} with half-extent {@code h}; draws only the faces whose bit is
     * not set in {@code skipMask} (bit order: 0=-X, 1=+X, 2=-Y, 3=+Y, 4=-Z, 5=+Z). Faces toward
     * connected tube segments are skipped so walls join the openings edge-to-edge.
     */
    private static void drawBoxFaces(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 c,
            float h, int skipMask, float red, float green, float blue, float alpha) {
        float minX = (float) c.x - h;
        float minY = (float) c.y - h;
        float minZ = (float) c.z - h;
        float maxX = (float) c.x + h;
        float maxY = (float) c.y + h;
        float maxZ = (float) c.z + h;
        if ((skipMask & (1 << 0)) == 0) {
            addQuad(pose, consumer, minX, minY, minZ, minX, minY, maxZ, minX, maxY, maxZ, minX, maxY, minZ, red, green, blue, alpha);
        }
        if ((skipMask & (1 << 1)) == 0) {
            addQuad(pose, consumer, maxX, minY, minZ, maxX, minY, maxZ, maxX, maxY, maxZ, maxX, maxY, minZ, red, green, blue, alpha);
        }
        if ((skipMask & (1 << 2)) == 0) {
            addQuad(pose, consumer, minX, minY, minZ, maxX, minY, minZ, maxX, minY, maxZ, minX, minY, maxZ, red, green, blue, alpha);
        }
        if ((skipMask & (1 << 3)) == 0) {
            addQuad(pose, consumer, minX, maxY, minZ, minX, maxY, maxZ, maxX, maxY, maxZ, maxX, maxY, minZ, red, green, blue, alpha);
        }
        if ((skipMask & (1 << 4)) == 0) {
            addQuad(pose, consumer, minX, minY, minZ, minX, maxY, minZ, maxX, maxY, minZ, maxX, minY, minZ, red, green, blue, alpha);
        }
        if ((skipMask & (1 << 5)) == 0) {
            addQuad(pose, consumer, minX, minY, maxZ, maxX, minY, maxZ, maxX, maxY, maxZ, minX, maxY, maxZ, red, green, blue, alpha);
        }
    }

    private static void drawFilledCube(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 c,
            float h, float red, float green, float blue, float alpha) {
        drawBoxFaces(pose, consumer, c, h, 0, red, green, blue, alpha);
    }

    /**
     * Single perpendicular quad closing the tube at an endpoint: plane passes through {@code at}
     * perpendicular to the {@code toward} segment axis, spanning ±h on the two transverse axes.
     */
    private static void drawEndCap(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 at, Vec3 toward,
            float h, float red, float green, float blue, float alpha) {
        int axis = segmentAxis(at, toward);
        if (axis < 0) {
            return;
        }
        float x = (float) at.x;
        float y = (float) at.y;
        float z = (float) at.z;
        if (axis == 0) {
            addQuad(pose, consumer, x, y - h, z - h, x, y - h, z + h, x, y + h, z + h, x, y + h, z - h, red, green, blue, alpha);
        } else if (axis == 1) {
            addQuad(pose, consumer, x - h, y, z - h, x - h, y, z + h, x + h, y, z + h, x + h, y, z - h, red, green, blue, alpha);
        } else {
            addQuad(pose, consumer, x - h, y - h, z, x + h, y - h, z, x + h, y + h, z, x - h, y + h, z, red, green, blue, alpha);
        }
    }

    private static void addQuad(
            PoseStack.Pose pose, VertexConsumer consumer,
            double ax, double ay, double az,
            double bx, double by, double bz,
            double cx, double cy, double cz,
            double dx, double dy, double dz,
            float red, float green, float blue, float alpha) {
        consumer.addVertex(pose, (float) ax, (float) ay, (float) az).setColor(red, green, blue, alpha);
        consumer.addVertex(pose, (float) bx, (float) by, (float) bz).setColor(red, green, blue, alpha);
        consumer.addVertex(pose, (float) cx, (float) cy, (float) cz).setColor(red, green, blue, alpha);
        consumer.addVertex(pose, (float) dx, (float) dy, (float) dz).setColor(red, green, blue, alpha);
    }

    /** Clears all rays (e.g. on client disconnect / level unload). */
    public static void clearAll() {
        RAYS.clear();
    }

    private record RayEntry(Vec3[] points, int argb, long expireGameTime) {}
}
