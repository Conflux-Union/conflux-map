package cn.net.rms.confluxmap.mc.navigation;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.navigation.PortalTraversal.Interior;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.state.property.Properties;

/** Inspect only portal blocks touching the player. Independent of the map's portal scanner. */
final class PortalContact {
    private PortalContact() {
    }

    static Interior find(final MinecraftClient client, final DimensionId dimension) {
        final var box = client.player.getBoundingBox();
        final BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int y = (int) Math.floor(box.minY); y < box.maxY; y++) {
            for (int x = (int) Math.floor(box.minX); x < box.maxX; x++) {
                for (int z = (int) Math.floor(box.minZ); z < box.maxZ; z++) {
                    if (portal(client.world, pos, x, y, z)) {
                        return bounds(client.world, dimension, pos, x, y, z);
                    }
                }
            }
        }
        return null;
    }

    private static Interior bounds(final ClientWorld world, final DimensionId dimension,
                                   final BlockPos.Mutable pos, final int x, final int y, final int z) {
        int left = x, right = x, bottom = y, top = y, front = z, back = z;
        final var state = world.getBlockState(pos.set(x, y, z));
        if (!state.contains(Properties.HORIZONTAL_AXIS)) {
            return null;
        }
        final Direction.Axis axis = state.get(Properties.HORIZONTAL_AXIS);
        // Vanilla Nether portals use HORIZONTAL_AXIS: Axis.X spans X and Y (fixed Z),
        // while Axis.Z spans Z and Y (fixed X). Require matching axis to isolate adjacent portals.
        while (y - bottom < 21 && portal(world, pos, x, bottom - 1, z, axis)) bottom--;
        while (top - y < 21 && portal(world, pos, x, top + 1, z, axis)) top++;
        if (axis == Direction.Axis.X) {
            while (x - left < 21 && portal(world, pos, left - 1, y, z, axis)) left--;
            while (right - x < 21 && portal(world, pos, right + 1, y, z, axis)) right++;
        } else {
            while (z - front < 21 && portal(world, pos, x, y, front - 1, axis)) front--;
            while (back - z < 21 && portal(world, pos, x, y, back + 1, axis)) back++;
        }
        return new Interior(dimension, left, bottom, front, right, top, back, axis == Direction.Axis.X);
    }

    private static boolean portal(final ClientWorld world, final BlockPos.Mutable pos,
                                  final int x, final int y, final int z) {
        final var state = world.getBlockState(pos.set(x, y, z));
        return state.isOf(Blocks.NETHER_PORTAL) && state.contains(Properties.HORIZONTAL_AXIS);
    }

    private static boolean portal(final ClientWorld world, final BlockPos.Mutable pos,
                                  final int x, final int y, final int z, final Direction.Axis axis) {
        final var state = world.getBlockState(pos.set(x, y, z));
        return state.isOf(Blocks.NETHER_PORTAL)
            && state.contains(Properties.HORIZONTAL_AXIS)
            && state.get(Properties.HORIZONTAL_AXIS) == axis;
    }
}
