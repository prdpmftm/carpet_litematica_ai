package dev.carpetlitematicaai.collab;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 脚手架柱位独占预约与轻量引用计数。一个 (x,z) 柱体同一时刻只有一个搭建者；
 * 其他假人不得抢放、拆掉或挤入它的施工阶段。activeUsers/dependentUsers 保留给
 * 未来跨任务复用和回收前原子复核。
 */
public final class ScaffoldReservationManager {
    public enum Direction { IDLE, CLIMBING, DESCENDING }

    public record ColumnKey(int x, int z) {}

    public static final class Reservation {
        private final ColumnKey column;
        private String owner;
        private long acquiredAt;
        private long expiresAt;
        private int priority;
        private Direction direction = Direction.IDLE;
        private final Set<String> activeUsers = new LinkedHashSet<>();
        private final Set<String> dependentUsers = new LinkedHashSet<>();

        private Reservation(ColumnKey column, String owner, long acquiredAt, long expiresAt, int priority) {
            this.column = column;
            this.owner = owner;
            this.acquiredAt = acquiredAt;
            this.expiresAt = expiresAt;
            this.priority = priority;
        }

        public ColumnKey column() { return column; }
        public String owner() { return owner; }
        public long acquiredAt() { return acquiredAt; }
        public long expiresAt() { return expiresAt; }
        public int priority() { return priority; }
        public Direction direction() { return direction; }
        public int activeUserCount() { return activeUsers.size(); }
        public int dependentUserCount() { return dependentUsers.size(); }
        public Set<String> activeUsers() { return Set.copyOf(activeUsers); }
        public Set<String> dependentUsers() { return Set.copyOf(dependentUsers); }
    }

    private final Map<ColumnKey, Reservation> reservations = new LinkedHashMap<>();

    public boolean tryReserve(String owner, int x, int z, long now, long ttl, int priority) {
        expire(now);
        ColumnKey key = new ColumnKey(x, z);
        Reservation existing = reservations.get(key);
        if (existing == null) {
            Reservation r = new Reservation(key, owner, now, now + Math.max(1, ttl), priority);
            r.activeUsers.add(owner);
            r.dependentUsers.add(owner);
            reservations.put(key, r);
            return true;
        }
        if (!existing.owner.equals(owner)) return false;
        existing.expiresAt = now + Math.max(1, ttl);
        existing.priority = priority;
        existing.activeUsers.add(owner);
        existing.dependentUsers.add(owner);
        return true;
    }

    public boolean refresh(String owner, int x, int z, long now, long ttl) {
        Reservation r = reservations.get(new ColumnKey(x, z));
        if (r == null || !r.owner.equals(owner) || r.expiresAt <= now) return false;
        r.expiresAt = now + Math.max(1, ttl);
        return true;
    }

    public void release(String owner, int x, int z) {
        Reservation r = reservations.get(new ColumnKey(x, z));
        if (r != null && r.owner.equals(owner)) reservations.remove(r.column());
    }

    public void releaseAll(String owner) {
        reservations.entrySet().removeIf(entry -> entry.getValue().owner.equals(owner));
    }

    public Reservation get(int x, int z, long now) {
        expire(now);
        return reservations.get(new ColumnKey(x, z));
    }

    public boolean isReservedByOther(String owner, int x, int z, long now) {
        Reservation r = get(x, z, now);
        return r != null && !r.owner.equals(owner);
    }

    public boolean isOwnedBy(String owner, int x, int z, long now) {
        Reservation r = get(x, z, now);
        return r != null && r.owner.equals(owner);
    }

    public String ownerOf(int x, int z, long now) {
        Reservation r = get(x, z, now);
        return r == null ? null : r.owner;
    }

    public int activeUsers(int x, int z, long now) {
        Reservation r = get(x, z, now);
        return r == null ? 0 : r.activeUsers.size();
    }

    public int countFor(String owner, long now) {
        expire(now);
        int count = 0;
        for (Reservation r : reservations.values()) {
            if (r.owner.equals(owner)) count++;
        }
        return count;
    }

    public List<ColumnKey> columnsForOwner(String owner, long now) {
        expire(now);
        List<ColumnKey> result = new ArrayList<>();
        for (Reservation r : reservations.values()) {
            if (r.owner.equals(owner)) result.add(r.column());
        }
        return result;
    }

    public void setDirection(String owner, int x, int z, Direction direction, long now) {
        Reservation r = reservations.get(new ColumnKey(x, z));
        if (r == null || !r.owner.equals(owner) || r.expiresAt <= now) return;
        r.direction = direction;
    }

    public void addActiveUser(String owner, int x, int z, String user, long now) {
        Reservation r = reservations.get(new ColumnKey(x, z));
        if (r == null || !r.owner.equals(owner) || r.expiresAt <= now) return;
        r.activeUsers.add(user);
    }

    public void addDependentUser(String owner, int x, int z, String user, long now) {
        Reservation r = reservations.get(new ColumnKey(x, z));
        if (r == null || !r.owner.equals(owner) || r.expiresAt <= now) return;
        r.dependentUsers.add(user);
    }

    public void removeActiveUser(String owner, int x, int z, String user) {
        Reservation r = reservations.get(new ColumnKey(x, z));
        if (r != null && r.owner.equals(owner)) r.activeUsers.remove(user);
    }

    public boolean canTeardown(String owner, int x, int z, long now) {
        Reservation r = get(x, z, now);
        if (r == null) return true;
        if (!r.owner.equals(owner)) return false;
        for (String user : r.activeUsers) {
            if (!user.equals(owner)) return false;
        }
        for (String user : r.dependentUsers) {
            if (!user.equals(owner)) return false;
        }
        return true;
    }

    public void expire(long now) {
        boolean any = false;
        for (Reservation r : reservations.values()) {
            if (r.expiresAt <= now) {
                any = true;
                break;
            }
        }
        if (any) reservations.entrySet().removeIf(entry -> entry.getValue().expiresAt <= now);
    }
}
