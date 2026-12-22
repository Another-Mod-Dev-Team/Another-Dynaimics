package net.unfamily.another_dynamics.duct.logistics;

import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;

/**
 * Mod-agnostic simulated insert probing for attached {@link IItemHandler} instances. Avoids
 * {@link DuctHandlerSlotSemantics#roleForSlot} on the insert path (extract/keep/limit counting still use it).
 *
 * <p>Handler-size strategy in {@link #canAcceptOne}: handlers up to {@link #STANDARD_SLOT_THRESHOLD} slots get an
 * exact full walk; larger handlers (drawer controllers expose hundreds of slots) answer optimistically
 * ("insert if possible"). Sampled rejections are unreliable on those: slots that are empty but reject inserts
 * (locked/void/compacting drawers at zero) poison any sample and would mask accepting slots further in
 * (Functional Storage / Storage Drawers controller networks). The authoritative insert count for scheduling
 * and insert limits always comes from {@link #estimateMaxInsertable}, which does a full leftover-shrinking
 * walk; genuinely full destinations converge via the short reject latch in the routing layer.
 */
public final class DuctItemInsertProbe {
    public static final int STANDARD_SLOT_THRESHOLD = 54;
    /** Cap for light {@link #canAcceptOne} walks (not used for capacity estimates). */
    public static final int SIMULATE_CALL_CIRCUIT_BREAKER = 64;
    /** Hard ceiling on slot visits during a full-handler capacity estimate. */
    public static final int ESTIMATE_SLOT_WALK_CAP = 4096;

    private DuctItemInsertProbe() {}

    /**
     * Whether {@code h} can absorb at least one unit of {@code probe} (count forced to 1). Exact for handlers
     * up to {@link #STANDARD_SLOT_THRESHOLD} slots; optimistic accept above that (see class javadoc).
     */
    public static boolean canAcceptOne(IItemHandler h, ItemStack probe) {
        if (probe.isEmpty() || h == null) {
            return false;
        }
        net.unfamily.another_dynamics.machine.sequential.SequentialBufferBlockEntity.beginSimulatedItemNeedProbe();
        try {
            int slots = h.getSlots();
            if (slots > STANDARD_SLOT_THRESHOLD) {
                // Bulk handler: sampled probes cannot distinguish "no room" from "rejecting empty slots";
                // stay optimistic and let estimateMaxInsertable decide the real count.
                return true;
            }
            ProbeCounter counter = new ProbeCounter(SIMULATE_CALL_CIRCUIT_BREAKER);
            ItemStack one = probe.copyWithCount(1);
            if (tryVirtualTail(h, one, counter)) {
                return true;
            }
            return standardCanAccept(h, one, counter);
        } finally {
            net.unfamily.another_dynamics.machine.sequential.SequentialBufferBlockEntity
                    .clearSimulatedItemNeedConsumed();
        }
    }

    /**
     * Simulated insert capacity up to {@code limit} on {@code h} without mutating it.
     * Uses a single leftover-shrinking pass across slots ({@code simulate=true}); independent
     * per-chunk restarts would over-report free space. This walk is authoritative: no sampled
     * pre-gate, so rejecting empty slots (locked/void drawers at zero) cannot hide real capacity.
     */
    public static int estimateMaxInsertable(IItemHandler h, ItemStack template, int limit) {
        if (limit <= 0 || template.isEmpty() || h == null) {
            return 0;
        }
        net.unfamily.another_dynamics.machine.sequential.SequentialBufferBlockEntity.beginSimulatedItemNeedProbe();
        try {
            int budget = estimateCallBudget(h.getSlots());
            ProbeCounter counter = new ProbeCounter(budget);
            ItemStack leftover = insertDirect(h, template.copyWithCount(limit), true, counter);
            int accepted = limit - leftover.getCount();
            return Math.max(0, accepted);
        } finally {
            net.unfamily.another_dynamics.machine.sequential.SequentialBufferBlockEntity
                    .clearSimulatedItemNeedConsumed();
        }
    }

    private static int estimateCallBudget(int slots) {
        if (slots <= 0) {
            return 1;
        }
        long budget = (long) slots + 1L;
        if (budget > ESTIMATE_SLOT_WALK_CAP) {
            return ESTIMATE_SLOT_WALK_CAP;
        }
        return (int) budget;
    }

    private static boolean tryVirtualTail(IItemHandler h, ItemStack one, ProbeCounter counter) {
        int slots = h.getSlots();
        if (slots <= 0) {
            return false;
        }
        int tail = slots - 1;
        if (!h.getStackInSlot(tail).isEmpty()) {
            return false;
        }
        ItemStack left = trackedInsert(h, tail, one.copy(), true, counter);
        return left.isEmpty();
    }

    private static boolean standardCanAccept(IItemHandler h, ItemStack one, ProbeCounter counter) {
        ItemStack remaining = one.copy();
        for (int i = 0; i < h.getSlots() && !remaining.isEmpty(); i++) {
            if (counter.exceeded()) {
                return false;
            }
            remaining = trackedInsert(h, i, remaining, true, counter);
        }
        return remaining.isEmpty();
    }

    private static ItemStack insertDirect(
            IItemHandler h, ItemStack stack, boolean simulate, ProbeCounter counter) {
        ItemStack remaining = stack.copy();
        for (int i = 0; i < h.getSlots() && !remaining.isEmpty(); i++) {
            if (counter.exceeded()) {
                return remaining;
            }
            remaining = trackedInsert(h, i, remaining, simulate, counter);
        }
        return remaining;
    }

    private static ItemStack trackedInsert(
            IItemHandler h, int slot, ItemStack stack, boolean simulate, ProbeCounter counter) {
        counter.calls++;
        return h.insertItem(slot, stack, simulate);
    }

    private static final class ProbeCounter {
        final int maxCalls;
        int calls;

        ProbeCounter(int maxCalls) {
            this.maxCalls = Math.max(1, maxCalls);
        }

        boolean exceeded() {
            return calls >= maxCalls;
        }
    }
}
