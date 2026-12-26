package dev.carpetlitematicaai.collab;

import net.minecraft.core.BlockPos;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 目标方块独占租约。所有调用都在服务端主线程完成；这里不做额外同步。
 * 租约按游戏 tick 过期，离线/暂停/卡住的假人不再刷新后会被其他成员接管。
 */
public final class TaskReservationManager {
    public static final class Lease {
        private String owner;
        private long acquiredAt;
        private long expiresAt;
        private int priority;

        private Lease(String owner, long acquiredAt, long expiresAt, int priority) {
            this.owner = owner;
            this.acquiredAt = acquiredAt;
            this.expiresAt = expiresAt;
            this.priority = priority;
        }

        public String owner() { return owner; }
        public long acquiredAt() { return acquiredAt; }
        public long expiresAt() { return expiresAt; }
        public int priority() { return priority; }
    }

    private final Map<BlockPos, Lease> leases = new LinkedHashMap<>();

    public boolean tryAcquire(BlockPos key, String owner, long now, long ttl, int priority) {
        expire(now);
        Lease existing = leases.get(key);
        if (existing == null) {
            leases.put(key.immutable(), new Lease(owner, now, now + Math.max(1, ttl), priority));
            return true;
        }
        if (!existing.owner.equals(owner)) return false;
        existing.expiresAt = now + Math.max(1, ttl);
        existing.priority = priority;
        return true;
    }

    public boolean refresh(BlockPos key, String owner, long now, long ttl) {
        Lease lease = leases.get(key);
        if (lease == null || !lease.owner.equals(owner) || lease.expiresAt <= now) return false;
        lease.expiresAt = now + Math.max(1, ttl);
        return true;
    }

    public void release(BlockPos key, String owner) {
        Lease lease = leases.get(key);
        if (lease != null && lease.owner.equals(owner)) leases.remove(key);
    }

    public void releaseAll(String owner) {
        leases.entrySet().removeIf(entry -> entry.getValue().owner.equals(owner));
    }

    public String ownerOf(BlockPos key, long now) {
        expire(now);
        Lease lease = leases.get(key);
        return lease == null ? null : lease.owner;
    }

    public boolean isHeldByOther(BlockPos key, String owner, long now) {
        String current = ownerOf(key, now);
        return current != null && !current.equals(owner);
    }

    public int countFor(String owner, long now) {
        expire(now);
        int count = 0;
        for (Lease lease : leases.values()) {
            if (lease.owner.equals(owner)) count++;
        }
        return count;
    }

    public void expire(long now) {
        leases.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
    }
}
