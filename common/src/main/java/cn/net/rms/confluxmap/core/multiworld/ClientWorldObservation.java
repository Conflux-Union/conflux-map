package cn.net.rms.confluxmap.core.multiworld;

import cn.net.rms.confluxmap.core.model.DimensionId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/** Stable, privacy-safe evidence observed for one upstream server visit. */
public record ClientWorldObservation(
    OptionalLong seedHash,
    Map<String, String> signals,
    Optional<SpawnPos> spawnPos,
    DimensionId dimension
) {
    public ClientWorldObservation {
        seedHash = Objects.requireNonNull(seedHash, "seedHash");
        final Map<String, String> normalized = new LinkedHashMap<>();
        for (final Map.Entry<String, String> entry : Objects.requireNonNull(signals, "signals").entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank()
                && entry.getValue() != null && !entry.getValue().isBlank()) {
                normalized.put(entry.getKey(), entry.getValue());
            }
        }
        signals = Map.copyOf(normalized);
        spawnPos = spawnPos == null ? Optional.empty() : spawnPos;
        dimension = dimension == null ? DimensionId.OVERWORLD : dimension;
    }

    public ClientWorldObservation(final OptionalLong seedHash, final Map<String, String> signals) {
        this(seedHash, signals, Optional.empty(), DimensionId.OVERWORLD);
    }

    public ClientWorldObservation(
        final OptionalLong seedHash,
        final Map<String, String> signals,
        final DimensionId dimension
    ) {
        this(seedHash, signals, Optional.empty(), dimension);
    }

    public ClientWorldObservation(
        final OptionalLong seedHash,
        final Map<String, String> signals,
        final SpawnPos spawnPos,
        final DimensionId dimension
    ) {
        this(seedHash, signals, Optional.ofNullable(spawnPos), dimension);
    }

    public ClientWorldObservation(
        final OptionalLong seedHash,
        final Map<String, String> signals,
        final DimensionId dimension,
        final SpawnPos spawnPos
    ) {
        this(seedHash, signals, Optional.ofNullable(spawnPos), dimension);
    }

    /** True when this observation carries dimension-local world evidence. */
    public boolean hasSignature() {
        return seedHash.isPresent() || spawnPos.isPresent();
    }
}
