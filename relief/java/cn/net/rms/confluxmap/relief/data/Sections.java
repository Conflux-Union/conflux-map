package cn.net.rms.confluxmap.relief.data;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
//#if MC>=260102
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.SingleValuePalette;
//#endif
//#if MC<=12111
//$$ import net.minecraft.block.BlockState;
//$$ import net.minecraft.world.chunk.PalettedContainer;
//#endif
//#if MC>=11802 && MC<=12111
//$$ import net.minecraft.world.chunk.SingularPalette;
//#endif
import org.jspecify.annotations.Nullable;

/** Reads a section's palette type, which vanilla keeps private. */
final class Sections {
    //#if MC>=260102
	private static final Field DATA;
	private static final Method PALETTE;
    //#endif
    //#if MC>=11802 && MC<=12108
	//$$ // The container's data record and its storage, found by type: outside the dev environment the
	//$$ // game runs with intermediary or SRG names. Null if the layout isn't the one expected.
	//$$ private static final java.lang.invoke.@Nullable MethodHandle STORAGE;
    //#endif
    //#if MC==11701
    //$$ private Sections() {}
    //#endif
//#if MC<=12108 || MC>=260102

//#endif
    //#if MC>=11802 && MC<=12108 || MC>=260102
	static {
    //#endif
        //#if MC>=11802 && MC<=12108
		//$$ java.lang.invoke.MethodHandle storage = null;
        //#endif
        //#if MC>=11802 && MC<=12108 || MC>=260102
		try {
        //#endif
        //#if MC>=260102
			DATA = PalettedContainer.class.getDeclaredField("data");
			DATA.setAccessible(true);
			PALETTE = DATA.getType().getDeclaredMethod("palette");
			PALETTE.setAccessible(true);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("PalettedContainer layout changed", e);
        //#endif
        //#if MC>=11802 && MC<=12108
			//$$ for (Field field : PalettedContainer.class.getDeclaredFields()) {
				//$$ Class<?> type = field.getType();
				//$$ if (!type.isRecord() || type.getEnclosingClass() != PalettedContainer.class) {
					//$$ continue;
				//$$ }
				//$$ for (java.lang.reflect.RecordComponent component : type.getRecordComponents()) {
					//$$ if (component.getType() == net.minecraft.util.collection.PaletteStorage.class) {
						//$$ field.setAccessible(true);
						//$$ Method accessor = component.getAccessor();
						//$$ accessor.setAccessible(true);
						//$$ java.lang.invoke.MethodHandles.Lookup lookup = java.lang.invoke.MethodHandles.lookup();
						//$$ storage = java.lang.invoke.MethodHandles.filterReturnValue(lookup.unreflectGetter(field), lookup.unreflect(accessor))
							//$$ .asType(java.lang.invoke.MethodType.methodType(net.minecraft.util.collection.PaletteStorage.class, PalettedContainer.class));
					//$$ }
				//$$ }
			//$$ }
		//$$ } catch (ReflectiveOperationException | RuntimeException e) {
			//$$ storage = null;
        //#endif
        //#if MC>=11802 && MC<=12108 || MC>=260102
		}
        //#endif
        //#if MC>=11802 && MC<=12108
		//$$ STORAGE = storage;
        //#endif
    //#if MC>=11802 && MC<=12108 || MC>=260102
	}
    //#endif
    //#if MC==11701
    //$$ static PalettedContainer<BlockState> copy(PalettedContainer<BlockState> states) {
        //$$ net.minecraft.network.PacketByteBuf data = new net.minecraft.network.PacketByteBuf(io.netty.buffer.Unpooled.buffer());
        //$$ try {
            //$$ states.toPacket(data);
            //$$ PalettedContainer<BlockState> snapshot = new net.minecraft.world.chunk.ChunkSection(0).getContainer();
            //$$ snapshot.fromPacket(data);
            //$$ return snapshot;
        //$$ } finally {
            //$$ data.release();
        //$$ }
    //$$ }
    //#endif

    //#if MC>=11802
	// The container's data record, then its storage and palette, found by type for every version:
	// outside the dev environment older games run with intermediary or SRG names. Null if the
	// layout isn't the one expected; readers then go block by block.
	private static final java.lang.invoke.@Nullable MethodHandle PACKED_DATA;
	private static final java.lang.invoke.@Nullable MethodHandle PACKED_STORAGE;
	private static final java.lang.invoke.@Nullable MethodHandle PACKED_PALETTE;
    //#endif
    //#if MC==11701
    //$$ static ChunkSnapshot.Packed packed(PalettedContainer<BlockState> states) {
        //$$ var table = new java.util.IdentityHashMap<BlockState, Integer>();
        //$$ var palette = new java.util.ArrayList<BlockState>();
        //$$ var storage = new net.minecraft.util.collection.PackedIntegerArray(8, 4096);
        //$$ for (int index = 0; index < 4096; index++) {
            //$$ BlockState state = states.get(index & 15, index >> 8, index >> 4 & 15);
            //$$ Integer slot = table.get(state);
            //$$ if (slot == null) {
                //$$ if (palette.size() == 256) return null;
                //$$ slot = palette.size();
                //$$ palette.add(state);
                //$$ table.put(state, slot);
            //$$ }
            //$$ storage.set(index, slot);
        //$$ }
        //$$ return new ChunkSnapshot.Packed(storage, palette.toArray(BlockState[]::new));
    //$$ }
    //#endif

    //#if MC>=11802
	static {
		java.lang.invoke.MethodHandle data = null;
		java.lang.invoke.MethodHandle storage = null;
		java.lang.invoke.MethodHandle palette = null;
		try {
			java.lang.invoke.MethodHandles.Lookup lookup = java.lang.invoke.MethodHandles.lookup();
			for (Field field : PalettedContainer.class.getDeclaredFields()) {
				Class<?> type = field.getType();
				if (!type.isRecord() || type.getEnclosingClass() != PalettedContainer.class || java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
					continue;
				}
				java.lang.invoke.MethodHandle s = null;
				java.lang.invoke.MethodHandle p = null;
				for (java.lang.reflect.RecordComponent component : type.getRecordComponents()) {
					Method accessor = component.getAccessor();
    //#endif
                    //#if MC>=260102
					if (component.getType() == net.minecraft.util.BitStorage.class) {
                    //#endif
                    //#if MC>=11802 && MC<=12111
					//$$ if (component.getType() == net.minecraft.util.collection.PaletteStorage.class) {
                    //#endif
                        //#if MC>=11802
						accessor.setAccessible(true);
                        //#endif
                    //#if MC>=260102
						s = lookup.unreflect(accessor).asType(java.lang.invoke.MethodType.methodType(net.minecraft.util.BitStorage.class, Object.class));
					} else if (component.getType() == net.minecraft.world.level.chunk.Palette.class) {
                    //#endif
                    //#if MC>=11802 && MC<=12111
						//$$ s = lookup.unreflect(accessor).asType(java.lang.invoke.MethodType.methodType(net.minecraft.util.collection.PaletteStorage.class, Object.class));
					//$$ } else if (component.getType() == net.minecraft.world.chunk.Palette.class) {
                    //#endif
                        //#if MC>=11802
						accessor.setAccessible(true);
                        //#endif
                        //#if MC>=260102
						p = lookup.unreflect(accessor).asType(java.lang.invoke.MethodType.methodType(net.minecraft.world.level.chunk.Palette.class, Object.class));
                        //#endif
                        //#if MC>=11802 && MC<=12111
						//$$ p = lookup.unreflect(accessor).asType(java.lang.invoke.MethodType.methodType(net.minecraft.world.chunk.Palette.class, Object.class));
                        //#endif
    //#if MC>=11802
					}
				}
				if (s != null && p != null) {
					field.setAccessible(true);
					data = lookup.unreflectGetter(field).asType(java.lang.invoke.MethodType.methodType(Object.class, PalettedContainer.class));
					storage = s;
					palette = p;
				}
			}
		} catch (ReflectiveOperationException | RuntimeException e) {
			data = null;
		}
		PACKED_DATA = data;
		PACKED_STORAGE = data == null ? null : storage;
		PACKED_PALETTE = data == null ? null : palette;
	}

	private Sections() {
	}

	/**
	 * The container's packed blocks: one palette index per block, indexed
	 * {@code (y << 8) | (z << 4) | x}, and the palette. Null if they can't be read, or the palette
	 * is the game's whole list of block states.
	 */
	@SuppressWarnings("unchecked")
	static ChunkSnapshot.@Nullable Packed packed(PalettedContainer<BlockState> states) {
		if (PACKED_DATA == null) {
			return null;
		}
		try {
			Object data = (Object) PACKED_DATA.invokeExact(states);
    //#endif
            //#if MC>=260102
			net.minecraft.util.BitStorage storage = (net.minecraft.util.BitStorage) PACKED_STORAGE.invokeExact(data);
			net.minecraft.world.level.chunk.Palette<BlockState> palette = (net.minecraft.world.level.chunk.Palette<BlockState>) (net.minecraft.world.level.chunk.Palette<?>) PACKED_PALETTE.invokeExact(data);
            //#endif
            //#if MC>=11802 && MC<=12111
			//$$ net.minecraft.util.collection.PaletteStorage storage = (net.minecraft.util.collection.PaletteStorage) PACKED_STORAGE.invokeExact(data);
			//$$ net.minecraft.world.chunk.Palette<BlockState> palette = (net.minecraft.world.chunk.Palette<BlockState>) (net.minecraft.world.chunk.Palette<?>) PACKED_PALETTE.invokeExact(data);
            //#endif
            //#if MC>=11802
			if (storage == null || palette == null || storage.getSize() != 4096) {
				return null;
			}
			// A palette with more places than the storage can pick is the game's whole list of block states.
            //#endif
            //#if MC>=260102
			int bits = storage.getBits();
            //#endif
            //#if MC>=11802 && MC<=12111
			//$$ int bits = storage.getElementBits();
            //#endif
            //#if MC>=11802
			int size = palette.getSize();
			if (bits > 8 || size > 1 << bits) {
				return null;
			}
			BlockState[] entries = new BlockState[size];
			for (int p = 0; p < size; p++) {
            //#endif
                //#if MC>=260102
				entries[p] = palette.valueFor(p);
                //#endif
                //#if MC>=11802 && MC<=12111
				//$$ entries[p] = palette.get(p);
                //#endif
    //#if MC>=11802
			}
			return new ChunkSnapshot.Packed(storage, entries);
		} catch (Throwable e) {
			return null;
		}
	}

	/** The block filling the section if it uses a single-value palette, otherwise null. */
	static @Nullable BlockState singleValue(PalettedContainer<BlockState> states) {
    //#endif
        //#if MC>=260102
		try {
			Object palette = PALETTE.invoke(DATA.get(states));
			return palette instanceof SingleValuePalette<?> ? states.get(0, 0, 0) : null;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
        //#endif
        //#if MC>=11802 && MC<=12108
		//$$ // No bitsPerEntry() yet. Storage of zero bits per entry only ever comes with the single-value
		//$$ // palette. The serialized size tells too, but works it out from the whole palette, slowly
		//$$ // with Lithium's: a single-value palette needs at most 6 bytes and has no storage, while any
		//$$ // other palette stores 4096 entries of at least one bit, 512 bytes or more (#180).
		//$$ if (STORAGE != null) {
			//$$ try {
				//$$ return ((net.minecraft.util.collection.PaletteStorage) STORAGE.invokeExact(states)).getElementBits() == 0 ? states.get(0, 0, 0) : null;
			//$$ } catch (Throwable e) {
				//$$ // Falls through to the size.
			//$$ }
        //#endif
        //#if MC>=11802 && MC<=12108 || MC>=260102
		}
        //#endif
        //#if MC>=12109 && MC<=12111
		//$$ // Outside the dev environment the game runs with intermediary names, so the private
		//$$ // fields can't be looked up by name. Storage of zero bits per entry only ever comes with the
		//$$ // single-value palette (Strategy.ZERO_BITS).
		//$$ return states.getElementBits() == 0 ? states.get(0, 0, 0) : null;
        //#endif
        //#if MC>=11802 && MC<=12108
		//$$ return states.getPacketSize() < 512 ? states.get(0, 0, 0) : null;
        //#endif
    //#if MC>=11802
	}
    //#endif
    //#if MC==11701
    //$$ static @Nullable BlockState singleValue(PalettedContainer<BlockState> states) {
        //$$ BlockState first = states.get(0, 0, 0);
        //$$ return states.hasAny(state -> state != first) ? null : first;
    //$$ }
    //#endif
}
