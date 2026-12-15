package cn.net.rms.confluxmap.core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.model.WorldIdentity;
import cn.net.rms.confluxmap.core.predict.StructureIndex;
import com.google.gson.Gson;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class ConfluxConfigCopyTest {
    private static final Gson GSON = new Gson();
    private static final WorldIdentity WORLD = WorldIdentity.multiplayer("play.example.net", "survival");
    private static final Set<String> MIGRATION_INPUTS = Set.of(
        "playerTrailDurationMinutes", "predictionStructureIconHideScale", "predictionStructureMaxLod"
    );
    private static final Set<String> EMPTY_ON_NULL = Set.of(
        "sharedWaypointCrossDimensionVisibleIds", "sharedWaypointCrossDimensionYById",
        "radarEntityTypeVisibility", "hiddenSharedWaypointIds", "collapsedSharedWaypointGroupIds",
        "crossWorldSeedObservations", "predictionStructureVisibility", "predictionManualSeeds"
    );

    @Test
    void copyPreservesEveryPublicInstanceFieldExceptMigrationInputs() throws IllegalAccessException {
        final ConfluxConfig defaults = new ConfluxConfig();
        for (final Field field : ConfluxConfig.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            // Change one field at a time, so swapped fields with equal defaults are caught too.
            final ConfluxConfig source = new ConfluxConfig();
            final Object value = nonDefaultValue(field, field.get(defaults));
            final String name = field.getName();
            assertNotEquals(json(field, field.get(defaults)), json(field, value), name);
            field.set(source, value);

            final Object actual = field.get(source.copy());
            if (MIGRATION_INPUTS.contains(name)) {
                assertNull(actual, name);
            } else {
                assertEquals(json(field, value), json(field, actual), name);
                if (EMPTY_ON_NULL.contains(name)) {
                    assertNotSame(value, actual, name);
                }
            }
        }
    }

    @Test
    void copyReplacesOnlyTheExpectedNullFieldsWithFreshDefaults() throws IllegalAccessException {
        final ConfluxConfig source = new ConfluxConfig();
        final ConfluxConfig defaults = new ConfluxConfig();
        for (final Field field : ConfluxConfig.class.getFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
                field.set(source, null);
            }
        }
        final ConfluxConfig first = source.copy();
        final ConfluxConfig second = source.copy();
        for (final Field field : ConfluxConfig.class.getFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                continue;
            }
            final String name = field.getName();
            assertNull(field.get(source), name);
            if (EMPTY_ON_NULL.contains(name)) {
                assertEquals(json(field, field.get(defaults)), json(field, field.get(first)), name);
                assertNotSame(field.get(first), field.get(second), name);
            } else {
                assertNull(field.get(first), name);
            }
        }
    }

    @Test
    void copyKeepsCollectionOrderAndLetsCallersEditMutableValuesIndependently() {
        final ConfluxConfig source = new ConfluxConfig();
        source.sharedWaypointCrossDimensionYById = twoEntries(42.0, 84.0);
        source.radarEntityTypeVisibility = twoEntries(false, true);
        source.sharedWaypointCrossDimensionVisibleIds = twoIds();
        source.hiddenSharedWaypointIds = twoIds();
        source.collapsedSharedWaypointGroupIds = twoIds();
        source.crossWorldSeedObservations.record(WORLD, 42L);
        source.predictionManualSeeds.set(WORLD, "42", "1.21.1");
        source.predictionStructureVisibility.setVisible(
            21, DimensionId.OVERWORLD, StructureIndex.StructureType.VILLAGE, false
        );

        final ConfluxConfig copy = source.copy();
        assertIndependentMap(source.sharedWaypointCrossDimensionYById, copy.sharedWaypointCrossDimensionYById);
        assertIndependentMap(source.radarEntityTypeVisibility, copy.radarEntityTypeVisibility);
        assertIndependentSet(source.sharedWaypointCrossDimensionVisibleIds, copy.sharedWaypointCrossDimensionVisibleIds);
        assertIndependentSet(source.hiddenSharedWaypointIds, copy.hiddenSharedWaypointIds);
        assertIndependentSet(source.collapsedSharedWaypointGroupIds, copy.collapsedSharedWaypointGroupIds);

        copy.crossWorldSeedObservations.record(WORLD, 84L);
        assertEquals(42L, source.crossWorldSeedObservations.observations(WORLD.serverId())
            .values().iterator().next().seedHash());
        assertEquals(84L, copy.crossWorldSeedObservations.observations(WORLD.serverId())
            .values().iterator().next().seedHash());
        assertTrue(copy.predictionManualSeeds.clear(WORLD));
        assertEquals(42L, source.predictionManualSeeds.get(WORLD).orElseThrow().seed());
        copy.predictionStructureVisibility.setVisible(
            21, DimensionId.OVERWORLD, StructureIndex.StructureType.VILLAGE, true
        );
        assertFalse(source.predictionStructureVisibility.isVisible(
            21, DimensionId.OVERWORLD, StructureIndex.StructureType.VILLAGE
        ));
    }

    private static String json(final Field field, final Object value) {
        return GSON.toJson(value, field.getGenericType());
    }

    private static Object nonDefaultValue(final Field field, final Object defaultValue) {
        final Class<?> type = field.getType();
        if (type.isEnum()) {
            for (final Object constant : type.getEnumConstants()) {
                if (constant != defaultValue) {
                    return constant;
                }
            }
        } else if (type == boolean.class) {
            return !(Boolean) defaultValue;
        } else if (type == int.class) {
            return (Integer) defaultValue + 1;
        } else if (type == long.class) {
            return (Long) defaultValue + 1L;
        } else if (type == double.class) {
            return (Double) defaultValue + 0.5;
        } else if (type == String.class) {
            return "edited " + field.getName();
        }
        return switch (field.getName()) {
            case "playerTrailDurationMinutes", "predictionStructureMaxLod" -> 7;
            case "predictionStructureIconHideScale" -> 0.5;
            case "sharedWaypointCrossDimensionYById" -> twoEntries(42.0, 84.0);
            case "radarEntityTypeVisibility" -> twoEntries(false, true);
            case "sharedWaypointCrossDimensionVisibleIds", "hiddenSharedWaypointIds",
                "collapsedSharedWaypointGroupIds" -> twoIds();
            case "crossWorldSeedObservations" -> {
                final CrossWorldSeedObservations value = new CrossWorldSeedObservations();
                value.record(WORLD, 42L);
                yield value;
            }
            case "predictionManualSeeds" -> {
                final ManualSeedConfig value = new ManualSeedConfig();
                value.set(WORLD, "42", "1.21.1");
                yield value;
            }
            case "predictionStructureVisibility" -> {
                final StructureVisibilityConfig value = new StructureVisibilityConfig();
                value.setVisible(21, DimensionId.OVERWORLD, StructureIndex.StructureType.VILLAGE, false);
                yield value;
            }
            default -> throw new AssertionError("Add a non-default copy fixture for " + field);
        };
    }

    private static <T> Map<String, T> twoEntries(final T first, final T second) {
        final Map<String, T> entries = new LinkedHashMap<>();
        entries.put("z", first);
        entries.put("a", second);
        return entries;
    }

    private static Set<String> twoIds() {
        return new LinkedHashSet<>(List.of("z", "a"));
    }

    private static void assertIndependentMap(final Map<String, ?> source, final Map<String, ?> copy) {
        assertEquals(List.of("z", "a"), new ArrayList<>(copy.keySet()));
        copy.clear();
        assertEquals(2, source.size());
    }

    private static void assertIndependentSet(final Set<String> source, final Set<String> copy) {
        assertEquals(List.of("z", "a"), new ArrayList<>(copy));
        copy.clear();
        assertEquals(2, source.size());
    }
}
