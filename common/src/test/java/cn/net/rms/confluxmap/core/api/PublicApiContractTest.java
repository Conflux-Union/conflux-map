package cn.net.rms.confluxmap.core.api;

import cn.net.rms.confluxmap.api.ActionApi;
import cn.net.rms.confluxmap.api.ApiStatus;
import cn.net.rms.confluxmap.api.ConfluxMapApi;
import cn.net.rms.confluxmap.api.ConfluxMapApiBridge;
import cn.net.rms.confluxmap.api.ConfluxMapEvents;
import cn.net.rms.confluxmap.api.ConfluxMapPlugin;
import cn.net.rms.confluxmap.api.Event;
import cn.net.rms.confluxmap.api.EventRegistration;
import cn.net.rms.confluxmap.api.IconApi;
import cn.net.rms.confluxmap.api.MapDataApi;
import cn.net.rms.confluxmap.api.MarkerApi;
import cn.net.rms.confluxmap.api.Nullable;
import cn.net.rms.confluxmap.api.OverlayApi;
import cn.net.rms.confluxmap.api.PositionApi;
import cn.net.rms.confluxmap.api.SharedWaypointApi;
import cn.net.rms.confluxmap.api.TerrainApi;
import cn.net.rms.confluxmap.api.WaypointApi;
import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reflection and behavioral contract suite guarding the public API guarantees:
 * tightened surface, nullability annotations, independent API version, and
 * {@link ApiStatus.Experimental} coverage.
 */
final class PublicApiContractTest {
    private static final List<Class<?>> PUBLIC_API_TYPES = List.of(
        ActionApi.class,
        ApiStatus.class,
        ConfluxMapApi.class,
        ConfluxMapEvents.class,
        ConfluxMapPlugin.class,
        Event.class,
        EventRegistration.class,
        IconApi.class,
        MapDataApi.class,
        MarkerApi.class,
        Nullable.class,
        OverlayApi.class,
        PositionApi.class,
        SharedWaypointApi.class,
        TerrainApi.class,
        WaypointApi.class
    );

    @Test
    void allPublicApiTypesCarryExperimentalAnnotation() {
        for (final Class<?> type : PUBLIC_API_TYPES) {
            assertTrue(
                type.isAnnotationPresent(ApiStatus.Experimental.class),
                () -> type.getName() + " must be annotated @ApiStatus.Experimental"
            );
        }
    }

    @Test
    void eventSurfaceDoesNotExposeFireOrHasListeners() {
        assertTrue(Event.class.isInterface());
        assertEquals(0, Event.class.getConstructors().length);
        final Set<String> publicMethods = Arrays.stream(Event.class.getMethods())
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertEquals(Set.of("register"), publicMethods);

        // The concrete implementation must not leak fire or hasListeners as public methods either.
        final EventChannel<String> channel = new EventChannel<>();
        final Set<String> runtimePublicMethods = Arrays.stream(channel.getClass().getMethods())
            .filter(m -> m.getDeclaringClass() != Object.class)
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertEquals(Set.of("register"), runtimePublicMethods);
    }

    @Test
    void eventRegistrationDoesNotExposeFactoryMethod() {
        assertTrue(EventRegistration.class.isInterface());
        assertTrue(AutoCloseable.class.isAssignableFrom(EventRegistration.class));
        assertEquals(0, EventRegistration.class.getConstructors().length);
        final Set<String> publicMethods = Arrays.stream(EventRegistration.class.getMethods())
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertEquals(Set.of("close"), publicMethods);
    }

    @Test
    void confluxMapApiDoesNotExposeInstallUninstallOrHolder() {
        final Set<String> methodNames = Arrays.stream(ConfluxMapApi.class.getMethods())
            .map(Method::getName)
            .collect(Collectors.toSet());
        assertFalse(methodNames.contains("install"));
        assertFalse(methodNames.contains("uninstall"));
        assertTrue(methodNames.contains("instance"));
        assertTrue(methodNames.contains("apiVersion"));
        assertTrue(methodNames.contains("version"));

        final Set<String> nestedClasses = Arrays.stream(ConfluxMapApi.class.getClasses())
            .map(Class::getSimpleName)
            .collect(Collectors.toSet());
        assertFalse(nestedClasses.contains("Holder"));
    }

    @Test
    void mutableEventPayloadsHaveNoPublicConstructors() {
        assertTrue(Modifier.isFinal(ConfluxMapEvents.WaypointListOpening.class.getModifiers()));
        assertEquals(0, ConfluxMapEvents.WaypointListOpening.class.getConstructors().length);

        assertTrue(Modifier.isFinal(ConfluxMapEvents.TeleportLandingResolve.class.getModifiers()));
        assertEquals(0, ConfluxMapEvents.TeleportLandingResolve.class.getConstructors().length);
    }

    @Test
    void internalBridgeRejectsNonCoreCallers() {
        assertThrows(
            SecurityException.class,
            () -> ConfluxMapApiBridge.install(null)
        );
        assertThrows(
            SecurityException.class,
            () -> ConfluxMapApiBridge.newWaypointListOpening(true, false)
        );
        assertThrows(
            SecurityException.class,
            () -> ConfluxMapApiBridge.newTeleportLandingResolve(0, 0, "minecraft:overworld", false)
        );
    }

    @Test
    void nullableAnnotationIsRuntimeAndDocumented() {
        assertTrue(Nullable.class.isAnnotationPresent(Documented.class));
        final Retention retention = Nullable.class.getAnnotation(Retention.class);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
    }

    @Test
    void nullableAnnotationsCoverNullableReturnValuesParametersAndRecordComponents() throws Exception {
        assertTrue(
            ConfluxMapEvents.WaypointListOpening.class
                .getMethod("requestedTab")
                .isAnnotationPresent(Nullable.class)
        );

        final RecordComponent mutationWaypoint = componentOf(WaypointApi.WaypointMutation.class, "waypoint");
        assertTrue(mutationWaypoint.isAnnotationPresent(Nullable.class));
        assertFalse(componentOf(WaypointApi.WaypointMutation.class, "result").isAnnotationPresent(Nullable.class));

        for (final RecordComponent component : WaypointApi.WaypointEdit.class.getRecordComponents()) {
            assertTrue(
                component.isAnnotationPresent(Nullable.class),
                () -> "WaypointEdit." + component.getName() + " must be @Nullable"
            );
        }

        assertFalse(componentOf(MarkerApi.ApiMarker.class, "id").isAnnotationPresent(Nullable.class));
        assertFalse(componentOf(MarkerApi.ApiMarker.class, "dimensionId").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(MarkerApi.ApiMarker.class, "label").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(MarkerApi.ApiMarker.class, "iconItemId").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(MarkerApi.ApiMarker.class, "iconKey").isAnnotationPresent(Nullable.class));

        assertTrue(IconApi.class.getMethod("unregisterIcon", String.class, String.class)
            .getParameters()[0].isAnnotationPresent(Nullable.class));
        assertTrue(IconApi.class.getMethod("unregisterIcon", String.class, String.class)
            .getParameters()[1].isAnnotationPresent(Nullable.class));
        assertTrue(IconApi.class.getMethod("hasIcon", String.class, String.class)
            .getParameters()[0].isAnnotationPresent(Nullable.class));
        assertTrue(IconApi.class.getMethod("hasIcon", String.class, String.class)
            .getParameters()[1].isAnnotationPresent(Nullable.class));

        assertTrue(PositionApi.PositionSource.class.getMethod("publish", Collection.class)
            .getParameters()[0].isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(PositionApi.ApiPosition.class, "label").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(PositionApi.ApiPosition.class, "yawDegrees").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(PositionApi.ApiPosition.class, "iconKey").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(PositionApi.ApiPosition.class, "iconItemId").isAnnotationPresent(Nullable.class));

        assertTrue(OverlayApi.OverlayLayer.class.getMethod("publish", Collection.class)
            .getParameters()[0].isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(OverlayApi.ApiPolygon.class, "holes").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(OverlayApi.ApiPolygon.class, "label").isAnnotationPresent(Nullable.class));

        assertTrue(TerrainApi.class.getMethod("writeChunks", Collection.class)
            .getParameters()[0].isAnnotationPresent(Nullable.class));
        assertTrue(TerrainApi.class.getMethod("writeChunk", TerrainApi.ExternalTerrainChunk.class)
            .getParameters()[0].isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(TerrainApi.ExternalTerrainChunk.class, "layer").isAnnotationPresent(Nullable.class));
        assertTrue(componentOf(TerrainApi.ExternalTerrainChunk.class, "light").isAnnotationPresent(Nullable.class));

        assertTrue(
            WaypointApi.class.getMethod("get", UUID.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            WaypointApi.class.getMethod("add", WaypointApi.WaypointEdit.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            WaypointApi.class.getMethod("update", UUID.class, WaypointApi.WaypointEdit.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            WaypointApi.class.getMethod("update", UUID.class, WaypointApi.WaypointEdit.class)
                .getParameters()[1].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            WaypointApi.class.getMethod("remove", UUID.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        for (final String setter : List.of("name", "dimensionId", "group", "iconItemId", "markerLabel")) {
            assertTrue(
                WaypointApi.WaypointEdit.Builder.class.getMethod(setter, String.class)
                    .getParameters()[0].isAnnotationPresent(Nullable.class),
                () -> "WaypointEdit.Builder." + setter + " parameter must be @Nullable"
            );
        }
        assertTrue(
            WaypointApi.WaypointEdit.Builder.class.getMethod("type", WaypointApi.WaypointType.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            SharedWaypointApi.class.getMethod("get", UUID.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        for (final String method : List.of("hasExploredChunk", "surfaceYAt", "biomeAt")) {
            final Method m = MapDataApi.class.getMethod(
                method, String.class, MapDataApi.ApiLayer.class, int.class, int.class
            );
            assertTrue(m.getParameters()[0].isAnnotationPresent(Nullable.class), () -> method + " dim");
            assertTrue(m.getParameters()[1].isAnnotationPresent(Nullable.class), () -> method + " layer");
        }
        assertTrue(
            MapDataApi.class.getMethod("predictedBiomeIdAt", String.class, int.class, int.class, int.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            MapDataApi.class.getMethod("predictedSurfaceYAt", String.class, int.class, int.class, int.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            MapDataApi.class.getMethod("snapshotTile", MapDataApi.ApiLayer.class, int.class, int.class, int.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            ActionApi.class.getMethod("openWaypointEditor", UUID.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            ActionApi.class.getMethod("requestTeleport", UUID.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
        assertTrue(
            ActionApi.class.getMethod("setLayerOverride", ActionApi.LayerOverride.class)
                .getParameters()[0].isAnnotationPresent(Nullable.class)
        );
    }

    @Test
    void nonNullRecordComponentsRejectNullAtConstruction() {
        assertThrows(
            NullPointerException.class,
            () -> new MarkerApi.ApiMarker(null, "minecraft:overworld", 0, 64, 0, "L", 0, null, true, true, 0)
        );
        assertThrows(
            NullPointerException.class,
            () -> new MarkerApi.ApiMarker("id", null, 0, 64, 0, "L", 0, null, true, true, 0)
        );
        assertThrows(
            NullPointerException.class,
            () -> new ConfluxMapEvents.SessionEvent(null, "w", "minecraft:overworld")
        );
        assertThrows(
            NullPointerException.class,
            () -> new ConfluxMapEvents.MapScreenEvent(null)
        );
        assertThrows(
            NullPointerException.class,
            () -> new ConfluxMapEvents.WaypointChangeEvent(null, List.of())
        );
        assertThrows(
            NullPointerException.class,
            () -> new ConfluxMapEvents.WaypointChangeEvent("w", null)
        );
        assertThrows(
            NullPointerException.class,
            () -> new ConfluxMapEvents.SharedWaypointChange(null)
        );
        assertThrows(
            NullPointerException.class,
            () -> new ConfluxMapEvents.LocationActionEvent(null, 0, 0, "minecraft:overworld", false)
        );
        assertThrows(
            NullPointerException.class,
            () -> new WaypointApi.WaypointMutation(null, null)
        );
        assertThrows(
            NullPointerException.class,
            () -> new WaypointApi.ApiWaypoint(
                null, "Home", "minecraft:overworld", 0, 64, 0, 0, "", true, false,
                WaypointApi.WaypointType.NORMAL, "", "", 0L
            )
        );
        assertThrows(
            NullPointerException.class,
            () -> new SharedWaypointApi.ApiSharedWaypoint(
                UUID.randomUUID(), null, "Base", "minecraft:overworld", 0, 64, 0, 0,
                WaypointApi.WaypointType.NORMAL, "", "", 0L
            )
        );
    }

    @Test
    void independentApiVersionIsPositiveAndDecoupled() {
        assertEquals(2, ConfluxMapApi.API_VERSION);
    }

    private static RecordComponent componentOf(final Class<?> recordType, final String name) {
        return Arrays.stream(recordType.getRecordComponents())
            .filter(c -> c.getName().equals(name))
            .findFirst()
            .orElseThrow();
    }
}
