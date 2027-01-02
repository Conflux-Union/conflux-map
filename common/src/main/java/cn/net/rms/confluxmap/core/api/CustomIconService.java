package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.EventRegistration;
import cn.net.rms.confluxmap.api.IconApi;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe registry of third-party RGBA icon images keyed by {@code (ownerId, iconKey)}.
 *
 * <p>Stores defensive CPU-side ARGB pixel snapshots with monotonically increasing revisions.
 * The Fabric render layer lazily uploads {@code MutableTexture}s on the render thread and
 * releases stale textures when revisions advance or entries are unregistered.
 */
public final class CustomIconService implements IconApi {
    public record IconId(String ownerId, String iconKey) {
    }

    public record IconImage(int width, int height, int[] argb, long revision) {
    }

    private final Map<IconId, IconImage> icons = new ConcurrentHashMap<>();
    private final AtomicLong nextRevision = new AtomicLong(0L);
    private final AtomicLong removalRevision = new AtomicLong(0L);

    @Override
    public EventRegistration registerIcon(
        final String ownerId,
        final String iconKey,
        final int width,
        final int height,
        final int[] argbPixels
    ) {
        if (ownerId == null || ownerId.isBlank() || iconKey == null || iconKey.isBlank()) {
            throw new IllegalArgumentException("ownerId and iconKey are required");
        }
        if (width < 1 || width > MAX_ICON_SIZE || height < 1 || height > MAX_ICON_SIZE) {
            throw new IllegalArgumentException(
                "icon dimensions must be in [1, " + MAX_ICON_SIZE + "]: " + width + "x" + height
            );
        }
        final int expectedLength = width * height;
        if (argbPixels == null || argbPixels.length != expectedLength) {
            throw new IllegalArgumentException(
                "argbPixels length must equal width * height (" + expectedLength + ")"
            );
        }
        final IconId id = new IconId(ownerId, iconKey);
        final IconImage image = new IconImage(
            width, height, argbPixels.clone(), nextRevision.incrementAndGet()
        );
        icons.put(id, image);
        return new Registration(() -> {
            if (icons.remove(id, image)) {
                removalRevision.incrementAndGet();
            }
        });
    }

    @Override
    public boolean unregisterIcon(final String ownerId, final String iconKey) {
        if (ownerId == null || ownerId.isBlank() || iconKey == null || iconKey.isBlank()) {
            return false;
        }
        final boolean removed = icons.remove(new IconId(ownerId, iconKey)) != null;
        if (removed) {
            removalRevision.incrementAndGet();
        }
        return removed;
    }

    @Override
    public boolean hasIcon(final String ownerId, final String iconKey) {
        if (ownerId == null || ownerId.isBlank() || iconKey == null || iconKey.isBlank()) {
            return false;
        }
        return icons.containsKey(new IconId(ownerId, iconKey));
    }

    /** Render-thread lookup; returns {@code null} when absent. */
    public IconImage find(final String ownerId, final String iconKey) {
        if (ownerId == null || ownerId.isBlank() || iconKey == null || iconKey.isBlank()) {
            return null;
        }
        return icons.get(new IconId(ownerId, iconKey));
    }

    /** Monotonic counter bumped on every removal so GPU texture caches can prune lazily. */
    public long removalRevision() {
        return removalRevision.get();
    }

    /** Snapshot of currently registered icon ids, used when pruning stale GPU textures. */
    public Set<IconId> activeIds() {
        return Set.copyOf(icons.keySet());
    }
}
