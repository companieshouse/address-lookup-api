package uk.gov.companieshouse.addresslookup.releasecore.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uk.gov.companieshouse.addresslookup.releasecore.aurora.AuroraOperations;
import uk.gov.companieshouse.addresslookup.releasecore.state.Release;
import uk.gov.companieshouse.addresslookup.releasecore.state.ReleaseFile;
import uk.gov.companieshouse.addresslookup.releasecore.state.ReleaseFileRepository;
import uk.gov.companieshouse.addresslookup.releasecore.state.ReleaseRepository;
import uk.gov.companieshouse.addresslookup.releasecore.state.Watermark;
import uk.gov.companieshouse.addresslookup.releasecore.state.WatermarkRepository;
import uk.gov.companieshouse.release.model.DatasetCatalog;
import uk.gov.companieshouse.release.model.SupplyType;

final class PromotionServiceTest {
    private static final LocalDate VALID_FROM = LocalDate.of(2026, 1, 1);
    private static final LocalDate VALID_TO = LocalDate.of(2026, 2, 1);

    private final UUID id = UUID.randomUUID();
    private final ReleaseRepository releases = mock(ReleaseRepository.class);
    private final ReleaseFileRepository files = mock(ReleaseFileRepository.class);
    private final WatermarkRepository watermarks = mock(WatermarkRepository.class);
    private final AuroraOperations aurora = mock(AuroraOperations.class);
    private final Release release = mock(Release.class);
    private final Watermark watermark = mock(Watermark.class);
    private final PromotionService service = new PromotionService(releases, files, watermarks, aurora);

    @BeforeEach
    void setUp() {
        when(watermarks.lock()).thenReturn(watermark);
        when(releases.lock(id)).thenReturn(Optional.of(release));
        when(release.getStatus()).thenReturn(Release.Status.PROCESSING);
        when(release.getSupplyType()).thenReturn(SupplyType.FULL);
        when(release.getValidFrom()).thenReturn(VALID_FROM);
        when(release.getValidTo()).thenReturn(VALID_TO);
        when(watermark.getDate()).thenReturn(VALID_FROM);
    }

    @Test
    void skipsReleaseThatIsNotProcessing() {
        when(release.getStatus()).thenReturn(Release.Status.COMPLETED);

        assertFalse(service.promote(id));
        verify(aurora, never()).promote(any(), any());
    }

    @Test
    void skipsReleaseWhoseValidFromIsNotTheWatermark() {
        when(watermark.getDate()).thenReturn(VALID_FROM.minusDays(1));

        assertFalse(service.promote(id));
        verify(aurora, never()).promote(any(), any());
    }

    @Test
    void skipsReleaseWithMissingFiles() {
        when(files.findByReleaseId(id)).thenReturn(Collections.emptyList());

        assertFalse(service.promote(id));
        verify(aurora, never()).promote(any(), any());
    }

    @Test
    void skipsReleaseWithFileNotReady() {
        var ready = files(false);
        when(files.findByReleaseId(id)).thenReturn(ready);

        assertFalse(service.promote(id));
        verify(aurora, never()).promote(any(), any());
    }

    @Test
    void promotesAndAdvancesWatermarkWhenEveryFileIsReady() {
        var ready = files(true);
        when(files.findByReleaseId(id)).thenReturn(ready);

        assertTrue(service.promote(id));
        verify(aurora).promote(SupplyType.FULL, id);
        verify(release).complete();
        verify(watermark).advance(VALID_TO);
    }

    private static List<ReleaseFile> files(boolean ready) {
        return DatasetCatalog.datasets().stream().map(d -> {
            var file = mock(ReleaseFile.class);
            when(file.ready(SupplyType.FULL)).thenReturn(ready);
            return file;
        }).toList();
    }
}
