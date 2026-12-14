package cn.net.rms.confluxmap.mc.navigation;

import cn.net.rms.confluxmap.ConfluxMapClient;
import cn.net.rms.confluxmap.ConfluxMapMod;
import cn.net.rms.confluxmap.compat.Texts;
import cn.net.rms.confluxmap.core.model.DimensionId;
import cn.net.rms.confluxmap.core.navigation.PortalTraversal;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner;
import cn.net.rms.confluxmap.core.navigation.RoutePlanner.Point;
import cn.net.rms.confluxmap.core.navigation.TravelNetwork;
import cn.net.rms.confluxmap.core.navigation.TravelNode;
import cn.net.rms.confluxmap.core.navigation.TravelStore;
import cn.net.rms.confluxmap.core.task.SessionGuard;
import cn.net.rms.confluxmap.core.waypoint.Waypoint;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderCatalog.Guidance;
import cn.net.rms.confluxmap.core.waypoint.WaypointRenderEntry;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import net.minecraft.client.MinecraftClient;

/** Session-bound controller. Only immutable network and destination snapshots reach workers. */
public final class NavigationClient {
    private static final int REFRESH_TICKS = 5;
    private final ConfluxMapClient app;
    private final TravelStore store;
    private final PortalTraversal traversal = new PortalTraversal();
    private SessionGuard.Session session = SessionGuard.Session.NONE;
    private SessionGuard.Session lastActiveSession = SessionGuard.Session.NONE;
    private UUID target;
    private boolean shared;
    private long revision = Long.MIN_VALUE;
    private Destination destination;
    private TravelNetwork plannedNetwork;
    private Future<RoutePlanner> pending;
    private RoutePlanner planner;
    private boolean captureArrival;
    private int cooldown;
    private Guidance guidance;
    private List<RoutePlanner.Leg> activeRoute = List.of();
    private TravelNode nextStop;

    private record Destination(String name, DimensionId dimension, double x, double y, double z) {
    }

    public NavigationClient(final ConfluxMapClient app, final Path root) {
        this.app = app;
        store = new TravelStore(root, app.executors().io(), ConfluxMapMod.LOGGER);
    }

    public TravelStore store() {
        return store;
    }

    public void onSessionChanged(final SessionGuard.Session next) {
        if (!next.active()) {
            // Preserve navigation, traversal, and in-memory TravelStore across transient
            // Session.NONE during dimension changes; real disconnects clear everything in tick().
            session = next;
            return;
        }
        if (lastActiveSession.active() && !lastActiveSession.world().equals(next.world())) {
            cancel();
            traversal.clear();
        } else if (!TravelNode.supported(next.dimension())) {
            cancel();
            traversal.clear();
        } else if (lastActiveSession.active() && !lastActiveSession.dimension().equals(next.dimension())) {
            traversal.changedDimension(next.dimension());
            captureArrival = true;
            resetRoute();
        }
        session = next;
        lastActiveSession = next;
        store.onSessionChanged(next);
    }

    public boolean isActive() {
        return target != null;
    }

    public List<RoutePlanner.Leg> activeRoute() {
        return activeRoute;
    }

    public TravelNode nextStop() {
        return nextStop;
    }

    public boolean navigatingTo(final WaypointRenderEntry entry) {
        return entry != null && !entry.sibling() && entry.id().equals(target) && entry.shared() == shared;
    }

    public void start(final WaypointRenderEntry entry) {
        if (entry == null || entry.sibling() || !session.active() || !TravelNode.supported(session.dimension())
            || !TravelNode.supported(entry.dimensionId()) || !app.companionSession().waypointsAllowed()) {
            return;
        }
        cancel();
        target = entry.id();
        shared = entry.shared();
        cooldown = 0;
    }

    public void cancel() {
        target = null;
        shared = false;
        revision = Long.MIN_VALUE;
        destination = null;
        captureArrival = false;
        resetRoute();
    }

    private void resetRoute() {
        guidance = null;
        activeRoute = List.of();
        nextStop = null;
        plannedNetwork = null;
        planner = null;
        cooldown = 0;
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
    }

    /**
     * Final client-shutdown path, called before the executor pools drain: stops route-planning
     * work that is no longer needed. Accepted travel-store writes are already queued on the IO
     * executor and drain with it.
     */
    public void shutdown() {
        cancel();
        traversal.clear();
        session = SessionGuard.Session.NONE;
        lastActiveSession = SessionGuard.Session.NONE;
    }

    public Guidance guidance() {
        return guidance;
    }

    public void tick(final MinecraftClient client) {
        if (!session.active()) {
            if (client.getNetworkHandler() == null) {
                cancel();
                traversal.clear();
                captureArrival = false;
                lastActiveSession = SessionGuard.Session.NONE;
                store.onSessionChanged(SessionGuard.Session.NONE);
            }
            return;
        }
        if (client.player != null && store.consumeWriteFailureAlert()) {
            sendChat(client, Texts.translatable("confluxmap.travel.write_failed"));
        }
        if (target == null && !store.network().hasUnpaired()) {
            traversal.clear();
            return;
        }
        if (client.player == null || client.world == null || !TravelNode.supported(session.dimension())) {
            return;
        }
        if (captureArrival) {
            captureArrival = false;
            traversal.arrivedAt(client.player.getX(), client.player.getZ());
        }
        if (!app.companionSession().waypointsAllowed()) {
            cancel();
            traversal.clear();
            return;
        }
        observePortals(client);
        if (target == null || cooldown-- > 0) {
            return;
        }
        cooldown = REFRESH_TICKS - 1;
        if (refreshDestination() && planReady()) {
            updateGuidance(client);
        }
    }

    private void observePortals(final MinecraftClient client) {
        if (store.network().hasUnpaired()) {
            traversal.tick(client.player.getX(), client.player.getZ());
            final var contact = PortalContact.find(client, session.dimension());
            if (contact != null) {
                final TravelNetwork current = store.network();
                final TravelNetwork next = traversal.contact(current, contact,
                    Texts.translatable("confluxmap.travel.portal").getString());
                if (next != current && store.update(session.world(), current, next)) {
                    sendChat(client, Texts.translatable("confluxmap.travel.paired_auto"));
                }
            }
        } else {
            traversal.clear();
        }
    }

    private boolean refreshDestination() {
        final var local = app.waypointService().current();
        if (local == null) {
            cancel();
            return false;
        }
        final long version = shared ? app.sharedWaypoints().revision() : local.revision();
        if (destination == null || revision != version) {
            revision = version;
            // Map entries may have scaled X/Z and a display-only Y override. Read the original.
            final Destination resolved = resolve();
            if (resolved == null || !TravelNode.supported(resolved.dimension)) {
                cancel();
                return false;
            }
            if (!resolved.equals(destination)) {
                destination = resolved;
                plannedNetwork = null;
            }
        }
        return true;
    }

    private boolean planReady() {
        if (plannedNetwork != store.network()) {
            if (pending != null) {
                pending.cancel(true);
                pending = null;
            }
            planner = null;
            guidance = null;
            activeRoute = List.of();
            nextStop = null;
            final TravelNetwork snapshot = store.network();
            plannedNetwork = snapshot;
            final Point goal = Point.at(destination.dimension, destination.x, destination.y, destination.z);
            pending = app.executors().side().submit(() -> new RoutePlanner(snapshot, goal));
        }
        if (pending != null) {
            if (!pending.isDone()) {
                cooldown = 0;
                return false;
            }
            final Future<RoutePlanner> finished = pending;
            pending = null;
            try {
                planner = finished.get();
            } catch (final CancellationException cancelled) {
                plannedNetwork = null;
                cooldown = 0;
                return false;
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                plannedNetwork = null;
                return false;
            } catch (final ExecutionException fault) {
                if (fault.getCause() instanceof CancellationException) {
                    plannedNetwork = null;
                    cooldown = 0;
                    return false;
                }
                ConfluxMapMod.LOGGER.error("Could not plan waypoint route", fault.getCause());
                cancel();
                return false;
            }
        }
        return planner != null;
    }

    private void updateGuidance(final MinecraftClient client) {
        final var player = client.player;
        final Point position = Point.at(session.dimension(), player.getX(), player.getY(), player.getZ());
        if (planner.arrived(position)) {
            final String arrivedName = destination.name;
            cancel();
            sendChat(client, Texts.translatable("confluxmap.travel.arrived", arrivedName));
            return;
        }
        final var route = planner.from(position);
        if (route == null) {
            cancel();
            sendChat(client, Texts.translatable("confluxmap.travel.unreachable"));
            return;
        }
        activeRoute = planner.pathFrom(position);
        final TravelNode next = route.entry();
        nextStop = next;
        final String name = next == null ? destination.name : stopLabel(next);
        final double markerY = next == null ? destination.y
            : next.kind() == TravelNode.Kind.HOLE
                ? (player.getY() >= RoutePlanner.ROOF_Y ? RoutePlanner.ROOF_Y : Math.min(RoutePlanner.ROOF_Y - 1, next.y()))
                : next.y();
        final var marker = new WaypointRenderEntry(WaypointRenderEntry.NAVIGATION_ID, "➤ " + name, session.dimension(),
            next == null ? destination.x : next.x() + 0.5,
            markerY,
            next == null ? destination.z : next.z() + 0.5,
            0xFF55FFAA, Waypoint.Type.NORMAL, WaypointRenderEntry.Source.LOCAL);
        guidance = new Guidance(target, shared, marker);
    }

    private static void sendChat(final MinecraftClient client, final net.minecraft.text.Text message) {
        if (client.player == null) return;
        //#if MC>=260100
        //$$ client.player.sendSystemMessage(message);
        //#else
        client.player.sendMessage(message, false);
        //#endif
    }

    private static String stopLabel(final TravelNode node) {
        final boolean portal = node.kind() == TravelNode.Kind.PORTAL;
        final String type = Texts.translatable(portal ? "confluxmap.travel.portal" : "confluxmap.travel.hole").getString();
        if (type.equals(node.name())) {
            return type;
        }
        return Texts.translatable(portal ? "confluxmap.travel.via_portal" : "confluxmap.travel.via_hole",
            node.name()).getString();
    }

    private Destination resolve() {
        if (shared) {
            return app.sharedWaypoints().find(target)
                .map(w -> new Destination(w.name(), w.dimensionId(), w.x(), w.y(), w.z())).orElse(null);
        }
        return app.waypointService().current().find(target)
            .map(w -> new Destination(w.name, w.dimensionId, w.x, w.y, w.z)).orElse(null);
    }
}
