package cn.net.rms.confluxmap.core.multiworld;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/** One client-owned logical world namespace beneath a multiplayer address. */
public final class ClientWorldProfile {
    /** Result of comparing a profile's stored dimension signature with an observation. */
    public enum DimensionSignatureMatch { MATCH, CONFLICT, ABSENT }

    private String id;
    private String storageId;
    private String displayName;
    private List<Binding> bindings;
    private Map<String, List<DimensionSignature>> dimensionSignatures;
    private boolean recognitionDisabled;
    private String velocityServerName;

    ClientWorldProfile() {
        // Gson
    }

    ClientWorldProfile(final String id, final String storageId, final String displayName) {
        this.id = requireText(id, "id");
        this.storageId = requireText(storageId, "storageId");
        this.displayName = requireText(displayName, "displayName");
        this.bindings = new ArrayList<>();
        this.dimensionSignatures = new LinkedHashMap<>();
    }

    public String id() {
        return id;
    }

    public String storageId() {
        return storageId;
    }

    public String displayName() {
        return displayName;
    }

    public int bindingCount() {
        return bindings == null ? 0 : bindings.size();
    }

    /** Total number of per-dimension signatures learned for this profile. */
    public int dimensionSignatureCount() {
        int count = 0;
        for (final List<DimensionSignature> signatures : signatures().values()) {
            if (signatures != null) {
                count += signatures.size();
            }
        }
        return count;
    }

    public Optional<String> velocityServerName() {
        return Optional.ofNullable(velocityServerName);
    }

    void rename(final String name) {
        displayName = requireText(name, "name");
    }

    void clearBindings() {
        bindings().clear();
        signatures().clear();
        velocityServerName = null;
        recognitionDisabled = true;
    }

    boolean recognitionDisabled() {
        return recognitionDisabled;
    }

    boolean matchesVelocityServer(final String serverName) {
        return Objects.equals(velocityServerName, serverName);
    }

    void bindVelocityServer(final String serverName) {
        velocityServerName = requireText(serverName, "serverName");
        recognitionDisabled = false;
    }

    /** Returns whether this profile has previously been observed on the supplied seed hash. */
    public boolean matchesSeed(final long seedHash) {
        for (final List<DimensionSignature> signatures : signatures().values()) {
            if (signatures == null) {
                continue;
            }
            for (final DimensionSignature signature : signatures) {
                if (signature.hasSeed && signature.seedHash == seedHash) {
                    return true;
                }
            }
        }
        return matchesLegacySeed(seedHash);
    }

    boolean matchesLegacySeed(final long seedHash) {
        for (final Binding binding : bindings()) {
            if (binding.hasSeed && binding.seedHash == seedHash) {
                return true;
            }
        }
        return false;
    }

    /** Whether any per-dimension signature has been learned for this profile. */
    public boolean hasDimensionSignatures() {
        for (final List<DimensionSignature> list : signatures().values()) {
            if (list != null && !list.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Compares the observation with the signatures recorded for its dimension. A dimension with no
     * recorded signature is {@link DimensionSignatureMatch#ABSENT}; one with records that all
     * conflict with the observation is {@link DimensionSignatureMatch#CONFLICT}.
     */
    public DimensionSignatureMatch matchDimension(final ClientWorldObservation observation) {
        Objects.requireNonNull(observation, "observation");
        if (!observation.hasSignature()) {
            return DimensionSignatureMatch.ABSENT;
        }
        final List<DimensionSignature> list = signatures().get(observation.dimension().toString());
        if (list == null || list.isEmpty()) {
            return DimensionSignatureMatch.ABSENT;
        }
        boolean hadComparable = false;
        for (final DimensionSignature signature : list) {
            if (signature.matches(observation)) {
                return DimensionSignatureMatch.MATCH;
            }
            if (signature.hasOverlappingField(observation)) {
                hadComparable = true;
            }
        }
        return hadComparable ? DimensionSignatureMatch.CONFLICT : DimensionSignatureMatch.ABSENT;
    }

    /** Learns the observation's seed/spawn signature for its dimension. */
    boolean learnDimension(final ClientWorldObservation observation) {
        if (!observation.hasSignature()) {
            return false;
        }
        final List<DimensionSignature> list = signatures().computeIfAbsent(
            observation.dimension().toString(), ignored -> new ArrayList<>()
        );
        for (final DimensionSignature signature : list) {
            if (signature.compatibleWith(observation)) {
                return signature.merge(observation);
            }
        }
        list.add(DimensionSignature.from(observation));
        return true;
    }

    int bestSignalMatch(final ClientWorldObservation observation) {
        int best = 0;
        for (final Binding binding : bindings()) {
            int matches = 0;
            for (final Map.Entry<String, String> signal : observation.signals().entrySet()) {
                if (signal.getValue().equals(binding.signals.get(signal.getKey()))) {
                    matches++;
                }
            }
            best = Math.max(best, matches);
        }
        return best;
    }

    /** Adds the observation's soft binding and dimension signature; returns whether anything changed. */
    boolean bind(final ClientWorldObservation observation) {
        boolean changed = false;
        final Binding next = Binding.from(observation);
        if (!bindings().contains(next)) {
            bindings.add(next);
            changed = true;
        }
        changed |= learnDimension(observation);
        recognitionDisabled = false;
        return changed;
    }

    boolean unbind(final ClientWorldObservation observation) {
        boolean changed = bindings().remove(Binding.from(observation));
        if (observation.hasSignature()) {
            final String dimensionKey = observation.dimension().toString();
            final List<DimensionSignature> list = signatures().get(dimensionKey);
            if (list != null) {
                changed |= list.removeIf(signature -> signature.matchesForUnbind(observation));
                if (list.isEmpty()) {
                    signatures().remove(dimensionKey);
                }
            }
        }
        return changed;
    }

    void normalize() {
        id = requireText(id, "id");
        storageId = requireText(storageId, "storageId");
        displayName = requireText(displayName, "displayName");
        if (velocityServerName != null) {
            velocityServerName = requireText(velocityServerName, "velocityServerName");
        }
        final List<Binding> valid = new ArrayList<>();
        if (bindings != null) {
            for (final Binding binding : bindings) {
                if (binding != null) {
                    binding.normalize();
                    if (!valid.contains(binding)) {
                        valid.add(binding);
                    }
                }
            }
        }
        bindings = valid;

        final Map<String, List<DimensionSignature>> normalizedSignatures = new LinkedHashMap<>();
        if (dimensionSignatures != null) {
            for (final Map.Entry<String, List<DimensionSignature>> entry : dimensionSignatures.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) {
                    continue;
                }
                final List<DimensionSignature> list = new ArrayList<>();
                for (final DimensionSignature signature : entry.getValue()) {
                    if (signature == null) {
                        continue;
                    }
                    signature.normalize();
                    if (signature.hasAnyField() && !list.contains(signature)) {
                        list.add(signature);
                    }
                }
                if (!list.isEmpty()) {
                    normalizedSignatures.put(entry.getKey(), list);
                }
            }
        }
        dimensionSignatures = normalizedSignatures;
    }

    private List<Binding> bindings() {
        if (bindings == null) {
            bindings = new ArrayList<>();
        }
        return bindings;
    }

    private Map<String, List<DimensionSignature>> signatures() {
        if (dimensionSignatures == null) {
            dimensionSignatures = new LinkedHashMap<>();
        }
        return dimensionSignatures;
    }

    private static String requireText(final String value, final String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value;
    }

    private static final class Binding {
        private boolean hasSeed;
        private long seedHash;
        private Map<String, String> signals;

        private Binding() {
            // Gson
        }

        static Binding from(final ClientWorldObservation observation) {
            final Binding binding = new Binding();
            final OptionalLong seed = observation.seedHash();
            binding.hasSeed = seed.isPresent();
            binding.seedHash = seed.orElse(0L);
            binding.signals = new LinkedHashMap<>(observation.signals());
            return binding;
        }

        void normalize() {
            signals = signals == null ? new LinkedHashMap<>() : new LinkedHashMap<>(signals);
            signals.entrySet().removeIf(entry -> entry.getKey() == null || entry.getKey().isBlank()
                || entry.getValue() == null || entry.getValue().isBlank());
        }

        @Override
        public boolean equals(final Object other) {
            return this == other || other instanceof final Binding binding
                && hasSeed == binding.hasSeed
                && seedHash == binding.seedHash
                && Objects.equals(signals, binding.signals);
        }

        @Override
        public int hashCode() {
            return Objects.hash(hasSeed, seedHash, signals);
        }
    }

    private static final class DimensionSignature {
        private boolean hasSeed;
        private long seedHash;
        private boolean hasSpawnPos;
        private int spawnX;
        private int spawnY;
        private int spawnZ;

        private DimensionSignature() {
            // Gson
        }

        static DimensionSignature from(final ClientWorldObservation observation) {
            final DimensionSignature signature = new DimensionSignature();
            signature.merge(observation);
            return signature;
        }

        boolean matches(final ClientWorldObservation observation) {
            boolean compared = false;
            if (observation.seedHash().isPresent() && hasSeed) {
                compared = true;
                if (seedHash != observation.seedHash().getAsLong()) {
                    return false;
                }
            }
            if (observation.spawnPos().isPresent() && hasSpawnPos) {
                compared = true;
                final SpawnPos spawn = observation.spawnPos().get();
                if (spawnX != spawn.x() || spawnY != spawn.y() || spawnZ != spawn.z()) {
                    return false;
                }
            }
            return compared;
        }

        boolean hasOverlappingField(final ClientWorldObservation observation) {
            return (observation.seedHash().isPresent() && hasSeed)
                || (observation.spawnPos().isPresent() && hasSpawnPos);
        }

        boolean matchesForUnbind(final ClientWorldObservation observation) {
            if (hasSpawnPos && observation.spawnPos().isEmpty()) {
                return false;
            }
            return matches(observation);
        }

        boolean compatibleWith(final ClientWorldObservation observation) {
            if (observation.seedHash().isPresent() && hasSeed
                && seedHash != observation.seedHash().getAsLong()) {
                return false;
            }
            if (observation.spawnPos().isPresent() && hasSpawnPos) {
                final SpawnPos spawn = observation.spawnPos().get();
                if (spawnX != spawn.x() || spawnY != spawn.y() || spawnZ != spawn.z()) {
                    return false;
                }
            }
            return true;
        }

        boolean merge(final ClientWorldObservation observation) {
            boolean changed = false;
            if (observation.seedHash().isPresent() && !hasSeed) {
                hasSeed = true;
                seedHash = observation.seedHash().getAsLong();
                changed = true;
            }
            if (observation.spawnPos().isPresent() && !hasSpawnPos) {
                final SpawnPos spawn = observation.spawnPos().get();
                hasSpawnPos = true;
                spawnX = spawn.x();
                spawnY = spawn.y();
                spawnZ = spawn.z();
                changed = true;
            }
            return changed;
        }

        void normalize() {
            if (!hasSeed) {
                seedHash = 0L;
            }
            if (!hasSpawnPos) {
                spawnX = 0;
                spawnY = 0;
                spawnZ = 0;
            }
        }

        boolean hasAnyField() {
            return hasSeed || hasSpawnPos;
        }

        @Override
        public boolean equals(final Object other) {
            return this == other || other instanceof final DimensionSignature that
                && hasSeed == that.hasSeed
                && seedHash == that.seedHash
                && hasSpawnPos == that.hasSpawnPos
                && spawnX == that.spawnX
                && spawnY == that.spawnY
                && spawnZ == that.spawnZ;
        }

        @Override
        public int hashCode() {
            return Objects.hash(hasSeed, seedHash, hasSpawnPos, spawnX, spawnY, spawnZ);
        }
    }
}
