package cn.net.rms.confluxmap.api;

/**
 * Registration of custom RGBA icon images keyed by {@code (ownerId, iconKey)}.
 *
 * <p>Registered icons can be referenced by both static {@link MarkerApi.ApiMarker}
 * entries and dynamic {@link PositionApi.ApiPosition} entries belonging to the same
 * {@code ownerId} (for example, player avatars or web-map marker sprites provided by
 * an external bridge mod).
 *
 * <p>Registration and unregistration are safe from any thread; GPU texture upload and
 * cleanup happen lazily on the client render thread.
 */
@ApiStatus.Experimental
public interface IconApi {
    /** Maximum width or height of one registered icon image, in pixels. */
    int MAX_ICON_SIZE = 256;

    /**
     * Registers or replaces an ARGB icon image under {@code (ownerId, iconKey)}.
     *
     * <p>{@code argbPixels} must contain {@code width * height} row-major 0xAARRGGBB
     * pixels ({@code y * width + x}) and is defensively copied. Calling this again for
     * the same {@code (ownerId, iconKey)} replaces the image in place; closing an older
     * handle will not remove a newer replacement.
     *
     * @throws IllegalArgumentException if {@code ownerId} or {@code iconKey} is {@code null}
     *                                  or blank, {@code width}/{@code height} is outside
     *                                  {@code [1, MAX_ICON_SIZE]}, or {@code argbPixels} is
     *                                  {@code null} or has the wrong length
     */
    EventRegistration registerIcon(
        String ownerId,
        String iconKey,
        int width,
        int height,
        int[] argbPixels
    );

    /**
     * Unregisters the icon under {@code (ownerId, iconKey)} if present. Returns
     * {@code true} if an icon was removed, or {@code false} if absent or either argument
     * is {@code null}.
     */
    boolean unregisterIcon(@Nullable String ownerId, @Nullable String iconKey);

    /**
     * Whether an icon is currently registered under {@code (ownerId, iconKey)}. Returns
     * {@code false} when either argument is {@code null}.
     */
    boolean hasIcon(@Nullable String ownerId, @Nullable String iconKey);
}
