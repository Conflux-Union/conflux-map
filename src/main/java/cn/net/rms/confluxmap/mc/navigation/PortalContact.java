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
        final Direction.Axis axis = world.getBlockState(pos.set(x, y, z)).get(Properties.AXIS);
        // A portal has one fixed block axis. Scan only its Y/plane axes so an adjacent
        // parallel portal cannot be folded into this contact bounds.
        if (axis == Direction.Axis.X) {
            while (y - bottom < 21 && portal(world, pos, x, bottom - 1, z)) bottom--;
            while (top - y < 21 && portal(world, pos, x, top + 1, z)) top++;
            while (z - front < 21 && portal(world, pos, x, y, front - 1)) front--;
            while (back - z < 21 && portal(world, pos, x, y, back + 1)) back++;
        } else {
            while (x - left < 21 && portal(world, pos, left - 1, y, z)) left--;
            while (right - x < 21 && portal(world, pos, right + 1, y, z)) right++;
            while (y - bottom < 21 && portal(world, pos, x, bottom - 1, z)) bottom--;
            while (top - y < 21 && portal(world, pos, x, top + 1, z)) top++;
        }
        return new Interior(dimension, left, bottom, front, right, top, back);
    }

    private static boolean portal(final ClientWorld world, final BlockPos.Mutable pos,
                                  final int x, final int y, final int z) {
        return world.getBlockState(pos.set(x, y, z)).isOf(Blocks.NETHER_PORTAL);
    }
}
