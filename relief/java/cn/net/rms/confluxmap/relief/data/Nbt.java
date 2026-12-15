package cn.net.rms.confluxmap.relief.data;

//#if MC>=260102
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
//#endif
//#if MC<=12111
//$$ import net.minecraft.nbt.NbtCompound;
//$$ import net.minecraft.nbt.NbtList;
//#endif
//#if MC<=12104
//$$ import net.minecraft.nbt.NbtElement;
//#endif
import org.jspecify.annotations.Nullable;

/**
 * Reading saved NBT the same way on every version: its getters changed in 1.21.5. A missing value
 * reads as an empty one. No client classes, so the server half uses it too.
 */
public final class Nbt {
	private Nbt() {
	}

    //#if MC>=260102
	public static CompoundTag compound(CompoundTag tag, String name) {
    //#endif
    //#if MC<=12111
	//$$ public static NbtCompound compound(NbtCompound tag, String name) {
    //#endif
        //#if MC>=12105
		return tag.getCompoundOrEmpty(name);
        //#endif
        //#if MC<=12104
		//$$ return tag.getCompound(name);
        //#endif
	}

    //#if MC>=260102
	public static CompoundTag compound(ListTag list, int index) {
    //#endif
    //#if MC<=12111
	//$$ public static NbtCompound compound(NbtList list, int index) {
    //#endif
        //#if MC>=12105
		return list.getCompoundOrEmpty(index);
        //#endif
        //#if MC<=12104
		//$$ return list.getCompound(index);
        //#endif
	}

    //#if MC>=260102
	public static ListTag list(CompoundTag tag, String name) {
    //#endif
    //#if MC<=12111
	//$$ public static NbtList list(NbtCompound tag, String name) {
    //#endif
        //#if MC>=12105
		return tag.getListOrEmpty(name);
        //#endif
        //#if MC<=12104
		//$$ return tag.getList(name, NbtElement.COMPOUND_TYPE);
        //#endif
	}

    //#if MC>=260102
	public static String string(CompoundTag tag, String name) {
		return tag.getStringOr(name, "");
    //#endif
    //#if MC<=12111
	//$$ public static String string(NbtCompound tag, String name) {
    //#endif
        //#if MC>=12105 && MC<=12111
		//$$ return tag.getString(name, "");
        //#endif
        //#if MC<=12104
		//$$ return tag.getString(name);
        //#endif
	}

    //#if MC>=260102
	public static int sectionY(CompoundTag section) {
		return section.getByteOr("Y", (byte) 0);
    //#endif
    //#if MC<=12111
	//$$ public static int sectionY(NbtCompound section) {
    //#endif
        //#if MC>=12105 && MC<=12111
		//$$ return section.getByte("Y", (byte) 0);
        //#endif
        //#if MC<=12104
		//$$ return section.getByte("Y");
        //#endif
	}

    //#if MC>=260102
	public static long longValue(CompoundTag tag, String name) {
		return tag.getLongOr(name, 0L);
    //#endif
    //#if MC<=12111
	//$$ public static long longValue(NbtCompound tag, String name) {
    //#endif
        //#if MC>=12105 && MC<=12111
		//$$ return tag.getLong(name, 0L);
        //#endif
        //#if MC<=12104
		//$$ return tag.getLong(name);
        //#endif
	}

    //#if MC>=260102
	public static byte @Nullable [] bytes(CompoundTag tag, String name) {
    //#endif
    //#if MC<=12111
	//$$ public static byte @Nullable [] bytes(NbtCompound tag, String name) {
    //#endif
        //#if MC>=12105
		return tag.getByteArray(name).orElse(null);
        //#endif
        //#if MC<=12104
		//$$ return tag.contains(name, NbtElement.BYTE_ARRAY_TYPE) ? tag.getByteArray(name) : null;
        //#endif
	}

    //#if MC>=260102
	public static long @Nullable [] longs(CompoundTag tag, String name) {
    //#endif
    //#if MC<=12111
	//$$ public static long @Nullable [] longs(NbtCompound tag, String name) {
    //#endif
        //#if MC>=12105
		return tag.getLongArray(name).orElse(null);
        //#endif
        //#if MC<=12104
		//$$ return tag.contains(name, NbtElement.LONG_ARRAY_TYPE) ? tag.getLongArray(name) : null;
        //#endif
	}
}
