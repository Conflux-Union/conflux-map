package cn.net.rms.confluxmap.core.pyramid;

/**
 * §3.7 dispatch capacity: {@code running < workerCap && uploads + running < UploadMailbox.CAPACITY}.
 * {@code uploadsInFlight} is the shared mailbox's pending count - every in-flight composition
 * ends in one queued upload, so starting more than the queue can still take would push finished
 * tiles back out of it. Wave-held slots subtract from {@code maxWorkers} at the call site
 * (PTS:1152-1154): the ledger holds only slots whose member already finished, the unfinished
 * members still count through running.
 */
public record SchedulerCapacity(int maxWorkers, int uploadsInFlight) {

    /** Whether starting one more composition (reaching {@code running} + 1) fits. */
    public boolean admits(final int running) {
        return running < maxWorkers
            && running + uploadsInFlight < UploadMailbox.CAPACITY;
    }
}
