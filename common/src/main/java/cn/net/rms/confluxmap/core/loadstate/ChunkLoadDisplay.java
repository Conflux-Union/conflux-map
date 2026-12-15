package cn.net.rms.confluxmap.core.loadstate;

public enum ChunkLoadDisplay {
    BOTH, DISTANCE, LEVELS;

    public ChunkLoadDisplay next() {
        return switch (this) {
            case BOTH -> DISTANCE;
            case DISTANCE -> LEVELS;
            case LEVELS -> BOTH;
        };
    }
}
