package net.unfamily.another_dynamics.client;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

import net.unfamily.another_dynamics.client.transit.DuctTransitPathGeometry;
import net.unfamily.another_dynamics.network.EnergyRayPathPayload;
import net.unfamily.another_dynamics.network.UnknownFluxRayPathPayload;

/**
 * Client renderer for energy/heat/Unknown Flux path rays as translucent beams instead of particles.
 * <p>
 * Payload handlers feed short-lived ray entries here (polyline + ARGB); the typed level render event
 * {@code AfterTranslucentBlocks} draws each segment as a camera-facing filled quad (debug quads
 * position+color format). Entries expire after a few ticks, so repeated sends along the same path
 * keep the beam alive while alpha fades near expiry. The event pose stack is translated by
 * {@code -camera} (iskalib marker convention); vertices go through the pose.
 */
public final class DuctRayRenderer {
    /** Ray lifetime in client ticks; server sends every few ticks, expiry yields a fade-out. */
    private static final int RAY_TTL_TICKS = 12;
    /** Beam cross-section (full thickness) in blocks. */
    private static final float BEAM_THICKNESS = 0.08f;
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
            sorted.sort(Comparator.comparingLong(e -> e.getValue().expireGameTime()));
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
    public static void onRenderLevelAfterTranslucent(RenderLevelStageEvent.AfterTranslucentBlocks event) {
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

        Vec3 cam = event.getLevelRenderState().cameraRenderState.pos;
        PoseStack poseStack = event.getPoseStack();
        poseStack.pushPose();
        poseStack.translate(-cam.x, -cam.y, -cam.z);
        PoseStack.Pose pose = poseStack.last();

        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();
        // QUADS + no cull so thin beams remain visible from any angle (iskalib marker convention).
        RenderType type = RenderTypes.debugQuads();
        VertexConsumer consumer = buffers.getBuffer(type);

        try {
            for (RayEntry ray : live) {
                long remaining = ray.expireGameTime() - now;
                float lifeFrac = Mth.clamp(remaining / (float) RAY_TTL_TICKS, 0.0f, 1.0f);
                drawRay(pose, consumer, ray, lifeFrac);
            }
            buffers.endBatch(type);
        } finally {
            poseStack.popPose();
        }
    }

    private static void drawRay(PoseStack.Pose pose, VertexConsumer consumer, RayEntry ray, float lifeFrac) {
        Vec3[] pts = ray.points();
        if (pts.length == 1) {
            // Single-point path: small centered cube as the burst substitute.
            int argb = ray.argb();
            float a = ((argb >>> 24) & 0xFF) / 255.0f * BEAM_ALPHA_SCALE * lifeFrac;
            float r = ((argb >> 16) & 0xFF) / 255.0f;
            float g = ((argb >> 8) & 0xFF) / 255.0f;
            float b = (argb & 0xFF) / 255.0f;
            float h = BEAM_THICKNESS;
            drawFilledCube(pose, consumer, pts[0], h, r, g, b, a);
            return;
        }
        for (int i = 0; i < pts.length - 1; i++) {
            drawSegment(pose, consumer, pts[i], pts[i + 1], ray.argb(), lifeFrac);
        }
    }

    private static void drawSegment(
            PoseStack.Pose pose, VertexConsumer consumer, Vec3 va, Vec3 vb, int argb, float lifeFrac) {
        int a = (argb >>> 24) & 0xFF;
        float alpha = (a / 255.0f) * BEAM_ALPHA_SCALE * lifeFrac;
        if (alpha <= 0.01f) {
            return;
        }
        float red = ((argb >> 16) & 0xFF) / 255.0f;
        float green = ((argb >> 8) & 0xFF) / 255.0f;
        float blue = (argb & 0xFF) / 255.0f;

        double dx = vb.x - va.x;
        double dy = vb.y - va.y;
        double dz = vb.z - va.z;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0e-4) {
            return;
        }
        // Face the camera: perpendicular offset from segment direction crossed with the view
        // direction, with vertical/horizontal fallbacks so the quad is never degenerate.
        Vec3 view = eventCameraLook();
        Vec3 dir = new Vec3(dx / len, dy / len, dz / len);
        Vec3 side = dir.cross(view);
        if (side.lengthSqr() < 1.0e-6) {
            side = dir.cross(new Vec3(0.0, 1.0, 0.0));
            if (side.lengthSqr() < 1.0e-6) {
                side = new Vec3(1.0, 0.0, 0.0);
            }
        }
        side = side.normalize().scale(BEAM_THICKNESS * 0.5);

        addQuad(
                pose, consumer,
                va.x + side.x, va.y + side.y, va.z + side.z,
                vb.x + side.x, vb.y + side.y, vb.z + side.z,
                vb.x - side.x, vb.y - side.y, vb.z - side.z,
                va.x - side.x, va.y - side.y, va.z - side.z,
                red, green, blue, alpha);
    }

    private static Vec3 eventCameraLook() {
        var cam = Minecraft.getInstance().gameRenderer.getMainCamera();
        org.joml.Vector3fc f = cam.forwardVector();
        return new Vec3(f.x(), f.y(), f.z());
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
        // Six faces via two-triangle quads, matching the debug quads layout.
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
