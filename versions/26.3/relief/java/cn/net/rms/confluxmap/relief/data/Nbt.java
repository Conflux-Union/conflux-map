package cn.net.rms.confluxmap.relief.data;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;

import org.jspecify.annotations.Nullable;

/**
 * Reading saved NBT the same way on every version: its getters changed in 1.21.5. A missing value
 * reads as an empty one. No client classes, so the server half uses it too.
 */
public final class Nbt {
	private Nbt() {
	}

	public static CompoundTag compound(CompoundTag tag, String name) {
		return tag.getCompoundOrEmpty(name);
	}

	public static CompoundTag compound(ListTag list, int index) {
		return list.getCompoundOrEmpty(index);
	}

	public static ListTag list(CompoundTag tag, String name) {
		return tag.getListOrEmpty(name);
	}

	public static String string(CompoundTag tag, String name) {
		return tag.getStringOr(name, "");
	}

	public static int sectionY(CompoundTag section) {
		return section.getByteOr("Y", (byte) 0);
	}

	public static long longValue(CompoundTag tag, String name) {
		return tag.getLongOr(name, 0L);
	}

	public static byte @Nullable [] bytes(CompoundTag tag, String name) {
		return tag.getByteArray(name).orElse(null);
	}

	public static long @Nullable [] longs(CompoundTag tag, String name) {
		return tag.getLongArray(name).orElse(null);
	}

}
