package uk.gov.companieshouse.release.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class DatasetCatalogTest {
    @Test
    void catalogueAllDatasetsButImportOnlyRoyalMail() {
        assertEquals(
                List.of(
                        "add_gb_royalmailaddress",
                        "add_isl_royalmailaddress",
                        "add_gb_builtaddress",
                        "add_gb_prebuildaddress",
                        "add_isl_builtaddress",
                        "add_isl_prebuildaddress"),
                DatasetCatalog.tables().stream().map(DatasetCatalog.Table::name).toList());
        assertEquals(6, Dataset.values().length);
        assertEquals(
                List.of(Dataset.ADD_GB_ROYALMAILADDRESS, Dataset.ADD_ISL_ROYALMAILADDRESS),
                DatasetCatalog.datasets());
        assertTrue(DatasetCatalog.datasets().stream().allMatch(Dataset::supportsDatabaseImport));
    }

    @ParameterizedTest
    @EnumSource(
            value = Dataset.class,
            names = {
                    "ADD_GB_BUILTADDRESS", "ADD_GB_PREBUILDADDRESS",
                    "ADD_ISL_BUILTADDRESS", "ADD_ISL_PREBUILDADDRESS"
            })
    void schema3DatasetsHaveCatalogueEntryButNoDatabaseMapping(Dataset dataset) {
        assertFalse(dataset.supportsDatabaseImport());
        assertEquals(dataset, Dataset.named(dataset.datasetName()));
        var table = DatasetCatalog.table(dataset);
        assertEquals("3.0", table.version());
        assertEquals("uprn", table.key());
        assertEquals(dataset.datasetName(), table.physical());
        assertTrue(table.header().startsWith("uprn,versiondate,"));
        assertTrue(table.header().endsWith(",geometry,positionalaccuracy,effectivestartdate,effectiveenddate"));
        assertFalse(table.header().contains("release_id"));
        assertThrows(IllegalStateException.class, () -> dataset.landing(SupplyType.FULL));
        assertThrows(IllegalStateException.class, () -> dataset.prepareCall(SupplyType.COU));
    }
}
