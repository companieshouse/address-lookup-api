-- Jira: ALS-188
-- Purpose: Register the six dataset contracts and the index definitions built after a load.
-- Author/team: Address Lookup Service
-- Date: 2026-12-01
-- active_table is the os_data table that holds the dataset: the Royal Mail tables keep their _v2
-- names while the NGD schema 3.0 tables are unsuffixed. index_definition lists the primary key and
-- indexes that os_control.create_active_indexes() builds on those (unindexed) tables.
-- The index_definition row shape is provisional for future import Lambda work.
CREATE TABLE os_control.schema_contract (
    dataset text NOT NULL,
    version text NOT NULL,
    active_table text NOT NULL,
    enabled boolean NOT NULL DEFAULT true,
    CONSTRAINT schema_contract_pkey PRIMARY KEY (dataset)
);

INSERT INTO os_control.schema_contract (dataset, version, active_table, enabled)
VALUES
    ('add_gb_royalmailaddress', '2.0', 'add_gb_royalmailaddress_v2', true),
    ('add_isl_royalmailaddress', '2.0', 'add_isl_royalmailaddress_v2', true),
    ('add_gb_builtaddress', '3.0', 'add_gb_builtaddress', true),
    ('add_gb_prebuildaddress', '3.0', 'add_gb_prebuildaddress', true),
    ('add_isl_builtaddress', '3.0', 'add_isl_builtaddress', true),
    ('add_isl_prebuildaddress', '3.0', 'add_isl_prebuildaddress', true);

CREATE TABLE os_control.index_definition (
    dataset text NOT NULL,
    table_name text NOT NULL,
    index_name text NOT NULL,
    index_type text NOT NULL CHECK (index_type IN ('primary_key', 'index')),
    definition text NOT NULL,
    CONSTRAINT index_definition_pkey PRIMARY KEY (dataset, index_name),
    CONSTRAINT index_definition_dataset_fkey
        FOREIGN KEY (dataset) REFERENCES os_control.schema_contract (dataset)
);

COMMENT ON TABLE os_control.index_definition IS
    'Provisional row contract; reconcile with the import Lambda FULL consumer when that work is scoped.';

-- Primary key (udprn for Royal Mail, uprn for NGD) plus the postcode lookup index for every dataset.
INSERT INTO os_control.index_definition (
    dataset, table_name, index_name, index_type, definition
)
SELECT
    c.dataset,
    'os_data.' || c.active_table,
    c.active_table || x.suffix,
    x.index_type,
    CASE
        WHEN x.index_type = 'index' THEN 'upper(replace(postcode, '' '', ''''))'
        WHEN c.dataset LIKE '%royalmailaddress' THEN 'udprn'
        ELSE 'uprn'
    END
FROM os_control.schema_contract c
CROSS JOIN (
    VALUES
        ('_pkey', 'primary_key'),
        ('_postcode_idx', 'index')
) AS x (suffix, index_type);
