package cn.net.rms.confluxmap.server.shared;

import cn.net.rms.confluxmap.core.net.shared.GroupRemoveS2C;
import cn.net.rms.confluxmap.core.net.shared.GroupUpsertS2C;
import cn.net.rms.confluxmap.core.net.shared.RemoveS2C;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointMessage;
import cn.net.rms.confluxmap.core.net.shared.SharedWaypointProto;
import cn.net.rms.confluxmap.core.net.shared.UpsertS2C;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Stateless mappings from shared-waypoint service results onto the wire: result codes and the
 * delta messages broadcast to subscribed peers.
 */
final class SharedWaypointWire {
    private SharedWaypointWire() {
    }

    /** Converts an applied service mutation into the deltas sent to subscribed modded clients. */
    static List<SharedWaypointMessage> deltaMessages(
        final SharedWaypointService.MutationResult mutation
    ) {
        Objects.requireNonNull(mutation, "mutation");
        if (!mutation.applied() || mutation.replayed()) {
            return List.of();
        }
        final List<SharedWaypointMessage> messages = new ArrayList<>(mutation.deltas().size());
        for (final SharedWaypointStore.Delta delta : mutation.deltas()) {
            final SharedWaypointMessage message = switch (delta.kind()) {
                case UPSERT -> new UpsertS2C(delta.revision(), delta.waypoint());
                case REMOVE -> new RemoveS2C(delta.revision(), delta.removedId());
                case GROUP_UPSERT -> new GroupUpsertS2C(delta.revision(), delta.group());
                case GROUP_REMOVE -> new GroupRemoveS2C(delta.revision(), delta.removedGroupId());
                case NOOP -> null;
            };
            if (message != null) {
                messages.add(message);
            }
        }
        return messages;
    }

    static int statusCode(final SharedWaypointService.MutationStatus status) {
        return switch (status) {
            case APPLIED -> SharedWaypointProto.RESULT_STATUS_APPLIED;
            case REJECTED -> SharedWaypointProto.RESULT_STATUS_REJECTED;
        };
    }

    static int errorCode(final SharedWaypointService.MutationError error, final int negotiatedMinor) {
        return switch (error) {
            case NONE -> SharedWaypointProto.RESULT_ERROR_NONE;
            case INVALID_REQUEST -> SharedWaypointProto.RESULT_ERROR_INVALID_REQUEST;
            case REVISION_CONFLICT -> SharedWaypointProto.RESULT_ERROR_REVISION_CONFLICT;
            case NOT_FOUND -> SharedWaypointProto.RESULT_ERROR_NOT_FOUND;
            case FORBIDDEN -> SharedWaypointProto.RESULT_ERROR_FORBIDDEN;
            case WORLD_QUOTA_EXCEEDED -> SharedWaypointProto.RESULT_ERROR_WORLD_QUOTA_EXCEEDED;
            case PLAYER_QUOTA_EXCEEDED -> SharedWaypointProto.RESULT_ERROR_PLAYER_QUOTA_EXCEEDED;
            case RATE_LIMITED -> SharedWaypointProto.RESULT_ERROR_RATE_LIMITED;
            case DUPLICATE_LOCATION -> negotiatedMinor >= 1
                ? SharedWaypointProto.RESULT_ERROR_DUPLICATE_LOCATION
                : SharedWaypointProto.RESULT_ERROR_INVALID_REQUEST;
            case PERSISTENCE_FAILED -> SharedWaypointProto.RESULT_ERROR_PERSISTENCE_FAILED;
            case ID_GENERATION_FAILED -> SharedWaypointProto.RESULT_ERROR_ID_GENERATION_FAILED;
            // No dedicated wire code for the group quota; the world quota is the closest stable error.
            case GROUP_QUOTA_EXCEEDED -> SharedWaypointProto.RESULT_ERROR_WORLD_QUOTA_EXCEEDED;
        };
    }
}
