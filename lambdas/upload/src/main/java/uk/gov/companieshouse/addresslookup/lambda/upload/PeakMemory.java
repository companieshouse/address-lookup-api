package uk.gov.companieshouse.addresslookup.lambda.upload;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.stream.Stream;

/**
 * The JVM's peak heap use. A warm Lambda reuses its JVM, so the handler resets the peak at the
 * start of each invocation to report that invocation's peak, not the container's.
 */
public final class PeakMemory {
    private static final long BYTES_PER_MB = 1024L * 1024L;

    private PeakMemory() {}

    /** Starts a new measurement: each heap pool's peak becomes its current use. */
    public static void reset() {
        heapPools().forEach(MemoryPoolMXBean::resetPeakUsage);
    }

    /** The peak heap use since the last reset, summed over the heap pools, in MB. */
    public static long peakHeapMb() {
        return heapPools().mapToLong(pool -> pool.getPeakUsage().getUsed()).sum() / BYTES_PER_MB;
    }

    private static Stream<MemoryPoolMXBean> heapPools() {
        return ManagementFactory.getMemoryPoolMXBeans().stream()
                .filter(pool -> pool.getType() == MemoryType.HEAP);
    }
}
