package cn.net.rms.confluxmap.core.store;

import static org.junit.jupiter.api.Assertions.assertSame;

import cn.net.rms.confluxmap.core.model.WorldIdentity;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class SessionSaveTrackerTest {

    @Test
    void olderSaveDoesNotOverwriteNewerRecordedSave() {
        final SessionSaveTracker tracker =
            new SessionSaveTracker(new WorldIdentity("local", "save-tracker-test"));
        final long first = tracker.nextMutation();
        final long second = tracker.nextMutation();
        final CompletableFuture<Boolean> newer = new CompletableFuture<>();
        final CompletableFuture<Boolean> older = new CompletableFuture<>();

        tracker.recordSave(second, newer);
        tracker.recordSave(first, older);

        assertSame(newer, tracker.lastSaveFuture());
        assertSame(newer, tracker.pendingFlush());
    }
}
