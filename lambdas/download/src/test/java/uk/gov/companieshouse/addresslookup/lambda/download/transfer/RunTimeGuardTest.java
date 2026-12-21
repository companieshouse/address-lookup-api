package uk.gov.companieshouse.addresslookup.lambda.download.transfer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

import com.amazonaws.services.lambda.runtime.Context;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
final class RunTimeGuardTest {
    private static final long MARGIN_MILLIS = RunTimeGuard.MARGIN.toMillis();
    // 10 s at the start throughput.
    private static final long SIZE_BYTES = 10 * RunTimeGuard.START_THROUGHPUT_BYTES_PER_SECOND;

    @Mock private Context context;

    @Test
    void theFirstFileStartedInTheRunIsNeverStopped() {
        var guard = new RunTimeGuard(context);

        assertDoesNotThrow(() -> guard.checkBeforeStart(file("first", SIZE_BYTES), Duration.ZERO));
        // Its in-run retry is not checked either.
        assertDoesNotThrow(
                () -> guard.checkBeforeStart(file("first", SIZE_BYTES), Duration.ofSeconds(5)));
    }

    @Test
    void usesTheStartThroughputBeforeAnyFileIsDownloaded() throws Exception {
        var guard = startedGuard();
        long requiredMillis = 10_000 + MARGIN_MILLIS;

        when(context.getRemainingTimeInMillis()).thenReturn((int) requiredMillis + 1);
        assertDoesNotThrow(() -> guard.checkBeforeStart(file("next", SIZE_BYTES), Duration.ZERO));

        when(context.getRemainingTimeInMillis()).thenReturn((int) requiredMillis);
        TimeGuardStop stop =
                assertThrows(
                        TimeGuardStop.class,
                        () -> guard.checkBeforeStart(file("next", SIZE_BYTES), Duration.ZERO));
        assertEquals(requiredMillis, stop.requiredMillis());
        assertEquals(requiredMillis, stop.remainingMillis());
        assertEquals(TimeGuardStop.LAST_ERROR, stop.getMessage());
    }

    @Test
    void usesTheMeasuredThroughputOfTheRunOnceAFileIsDownloaded() throws Exception {
        var guard = startedGuard();
        // 1,000 bytes in 2 s: SIZE_BYTES needs SIZE_BYTES * 2 ms.
        guard.recordDownload(1_000, 2_000);
        long requiredMillis = SIZE_BYTES * 2 + MARGIN_MILLIS + 5_000;

        when(context.getRemainingTimeInMillis()).thenReturn((int) requiredMillis);

        TimeGuardStop stop =
                assertThrows(
                        TimeGuardStop.class,
                        () -> guard.checkBeforeStart(file("next", SIZE_BYTES), Duration.ofSeconds(5)));
        assertEquals(requiredMillis, stop.requiredMillis());
    }

    @Test
    void aFileWithNoSizeNeedsOnlyTheMarginAndTheWait() throws Exception {
        var guard = startedGuard();

        when(context.getRemainingTimeInMillis()).thenReturn((int) MARGIN_MILLIS + 1);
        assertDoesNotThrow(() -> guard.checkBeforeStart(file("next", null), Duration.ZERO));

        when(context.getRemainingTimeInMillis()).thenReturn((int) MARGIN_MILLIS);
        assertThrows(
                TimeGuardStop.class, () -> guard.checkBeforeStart(file("next", null), Duration.ZERO));
    }

    private RunTimeGuard startedGuard() throws TimeGuardStop {
        var guard = new RunTimeGuard(context);
        guard.checkBeforeStart(file("first", SIZE_BYTES), Duration.ZERO);
        return guard;
    }

    private static ListedFile file(String name, Long sizeBytes) {
        return new ListedFile(
                "dataset", name + ".zip", "https://example/" + name, "0".repeat(32), sizeBytes,
                "landing/" + name);
    }
}
