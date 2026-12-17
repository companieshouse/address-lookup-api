package uk.gov.companieshouse.addresslookup.dboperation.fullload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingRequest;
import software.amazon.awssdk.services.s3.model.GetObjectTaggingResponse;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.Tag;
import software.amazon.awssdk.services.s3.paginators.ListObjectsV2Iterable;

class S3LandingSourceTest {

    private final S3Client s3 = mock(S3Client.class);
    private final S3LandingSource landing = new S3LandingSource(s3);

    @Test
    void listKeysReturnsEveryKeyUnderThePrefix() {
        var paginator = mock(ListObjectsV2Iterable.class);
        when(paginator.contents())
                .thenReturn(() -> List.of(
                        S3Object.builder().key("monthly_full/26094/158437/a.csv").build(),
                        S3Object.builder().key("monthly_full/26094/158437/b.csv").build())
                        .iterator());
        when(s3.listObjectsV2Paginator(any(Consumer.class))).thenReturn(paginator);

        assertEquals(
                List.of("monthly_full/26094/158437/a.csv", "monthly_full/26094/158437/b.csv"),
                landing.listKeys("bucket", "monthly_full/26094/158437/"));
    }

    @Test
    void scanStatusIsTheGuardDutyTagValue() {
        when(s3.getObjectTagging(any(GetObjectTaggingRequest.class)))
                .thenReturn(GetObjectTaggingResponse.builder()
                        .tagSet(
                                Tag.builder().key("other").value("x").build(),
                                Tag.builder().key(LandingSource.SCAN_STATUS_TAG).value(LandingSource.CLEAN).build())
                        .build());

        assertEquals(Optional.of(LandingSource.CLEAN), landing.scanStatus("bucket", "key"));
    }

    @Test
    void scanStatusIsEmptyWhileTheObjectIsUntagged() {
        when(s3.getObjectTagging(any(GetObjectTaggingRequest.class)))
                .thenReturn(GetObjectTaggingResponse.builder().tagSet(List.of()).build());

        assertEquals(Optional.empty(), landing.scanStatus("bucket", "key"));
    }
}
