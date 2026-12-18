package net.unfamily.another_dynamics.client;

import java.util.ArrayList;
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
 * Client renderer for energy/heat/Unknown Flux path rays as translucent tubes instead of particles.
 * <p>
 * Payload handlers feed short-lived ray entries here (polyline + ARGB); the level render stage
 * {@code AFTER_TRANSLUCENT_BLOCKS} draws each axis-aligned polyline segment as a square-section
 * tube (4 fixed side faces, no view dependence) through the custom {@link #BEAM} type (QUADS
 * position+color; LEQUAL depth test, no depth write, no cull and no debug z-layering so tubes
 * stay inside the duct bore). Corners where the axis changes get a slightly larger junction cube
 * so consecutive tube faces join seamlessly; open tube ends are closed with small caps. Entries
 * expire after a few ticks, so repeated sends along the same path keep the beam alive while alpha
 * fades near expiry. The event pose stack is translated by {@code -camera} (iskalib marker
 * convention); vertices go through the pose.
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

    /** Ray lifetime in client ticks; server sends every few ticks, expiry yields a fade-out. */
    private static final int RAY_TTL_TICKS = 12;
    /** Junction cube scale relative to the tube half-thickness (rubber-join look at corners). */
    private static final float JUNCTION_SCALE = 1.2f;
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

    /** True when the current config style is particles (renderer stays unused). */
    public static boolean styleUsesParticles() {
        return net.unfamily.another_dynamics.Config.RAY_RENDER_STYLE.get()
                == net.unfamily.another_dynamics.Config.RayRenderStyle.PARTICLES;
    }

    /** True when the current config style is off (renderer unused; server also skips packets). */
    public static boolean styleOff() {
        return net.unfamily.another_dynamics.Config.RAY_RENDER_STYLE.get()
                == net.unfamily.another_dynamics.Config.RayRenderStyle.OFF;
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
        long expire = mc.level.getGameTime() + RAY_TTL_TICKS;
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
        if (RAYS.isEmpty() || styleOff() || styleUsesParticles()) {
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
        // Custom QUADS beam type: depth-tested without debug z-layering so beams hide behind
        // blocks like the particles did and stay inside the duct bore.
        VertexConsumer consumer = buffers.getBuffer(BEAM);
        // Half thickness of the square section, resolved once per frame from config.
        float h = (float) (net.unfamily.another_dynamics.Config.rayBeamThickness() / 2.0);

        try {
            for (RayEntry ray : live) {
                long remaining = ray.expireGameTime() - now;
                float lifeFrac = Mth.clamp(remaining / (float) RAY_TTL_TICKS, 0.0f, 1.0f);
                drawRay(pose, consumer, ray, lifeFrac, h);
            }
            buffers.endBatch(BEAM);
        } finally {
            poseStack.popPose();
        }
    }

    private static void drawRay(PoseStack.Pose pose, VertexConsumer consumer, RayEntry ray, float lifeFrac, float h) {
        Vec3[] pts = ray.points();
        int argb = ray.argb();
        float a = ((argb >>> 24) & 0xFF) / 255.0f * BEAM_ALPHA_SCALE * lifeFrac;
        float r = ((argb >> 16) & 0xFF) / 255.0f;
        float g = ((argb >> 8) & 0xFF) / 255.0f;
        float b = (argb & 0xFF) / 255.0f;
        if (a <= 0.01f) {
            return;
        }
        if (pts.length == 1) {
            // Single-point path: centered cube as the burst substitute.
            drawFilledCube(pose, consumer, pts[0], h * JUNCTION_SCALE, r, g, b, a);
            return;
        }
        // Tube sections for every segment; a slightly larger cube joins the tube at corners
        // (axis changes) so consecutive fixed-orientation faces meet without visible seams.
        for (int i = 0; i < pts.length - 1; i++) {
            drawTube(pose, consumer, pts[i], pts[i + 1], h, r, g, b, a);
        }
        drawFilledCube(pose, consumer, pts[0], h, r, g, b, a);
        drawFilledCube(pose, consumer, pts[pts.length - 1], h, r, g, b, a);
        for (int i = 1; i < pts.length - 1; i++) {
            int axisPrev = segmentAxis(pts[i - 1], pts[i]);
            int axisNext = segmentAxis(pts[i], pts[i + 1]);
            if (axisPrev >= 0 && axisNext >= 0 && axisPrev != axisNext) {
                drawFilledCube(pose, consumer, pts[i], h * JUNCTION_SCALE, r, g, b, a);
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
     * Square-section tube between two points: 4 fixed side faces built from the two axes
     * perpendicular to the segment axis. No view dependence, so parallel pipes never appear to
     * intersect and corners stay visually continuous via junction cubes.
     */
    private static void drawTube(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 va, Vec3 vb,
            float h, float red, float green, float blue, float alpha) {
        int axis = segmentAxis(va, vb);
        if (axis < 0) {
            return;
        }
        float dx0 = (float) va.x;
        float dy0 = (float) va.y;
        float dz0 = (float) va.z;
        float dx1 = (float) vb.x;
        float dy1 = (float) vb.y;
        float dz1 = (float) vb.z;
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
                // Faces perpendicular to Z, spanning full X width.
                addQuad(pose, consumer, px, dy0, pz, mx, dy0, pz, mx, dy0, mz, px, dy0, mz, red, green, blue, alpha);
                addQuad(pose, consumer, px, dy1, pz, mx, dy1, pz, mx, dy1, mz, px, dy1, mz, red, green, blue, alpha);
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

    private static void drawFilledCube(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 c,
            float h, float red, float green, float blue, float alpha) {
        float minX = (float) c.x - h;
        float minY = (float) c.y - h;
        float minZ = (float) c.z - h;
        float maxX = (float) c.x + h;
        float maxY = (float) c.y + h;
        float maxZ = (float) c.z + h;
        // Six faces via QUADS, matching the beam vertex layout.
        addQuad(pose, consumer, minX, minY, minZ, maxX, minY, minZ, maxX, minY, maxZ, minX, minY, maxZ, red, green, blue, alpha);
        addQuad(pose, consumer, minX, maxY, minZ, minX, maxY, maxZ, maxX, maxY, maxZ, maxX, maxY, minZ, red, green, blue, alpha);
        addQuad(pose, consumer, minX, minY, minZ, minX, maxY, minZ, maxX, maxY, minZ, maxX, minY, minZ, red, green, blue, alpha);
        addQuad(pose, consumer, minX, minY, maxZ, maxX, minY, maxZ, maxX, maxY, maxZ, minX, maxY, maxZ, red, green, blue, alpha);
        addQuad(pose, consumer, minX, minY, minZ, minX, minY, maxZ, minX, maxY, maxZ, minX, maxY, minZ, red, green, blue, alpha);
        addQuad(pose, consumer, maxX, minY, minZ, maxX, minY, maxZ, maxX, maxY, maxZ, maxX, maxY, minZ, red, green, blue, alpha);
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
