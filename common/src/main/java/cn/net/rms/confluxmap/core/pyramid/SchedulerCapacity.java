package cn.net.rms.confluxmap.core.pyramid;

/**
 * Dispatch capacity. Every composition needs upload room: {@code uploadsInFlight} is the
 * shared mailbox's pending count and every in-flight composition ends in one more upload, so
 * starting more than the queue can take pushes finished tiles back out. Only cheap work is
 * excused from a worker slot.
 */
public record SchedulerCapacity(int maxWorkers, int uploadsInFlight) {

    /** Whether the queue can still take the upload of one more in-flight composition. */
    public boolean uploadRoom(final int running) {
        return running + uploadsInFlight < UploadMailbox.CAPACITY;
    }

    /** Whether a worker is free for one more composition. */
    public boolean workerRoom(final int running) {
        return running < maxWorkers;
    }
}
