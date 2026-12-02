#!/usr/bin/env python3
"""Import a downloaded FULL release into the local Compose database, never AWS."""

import argparse
import csv
import datetime
import json
from pathlib import Path
import re
import subprocess
import sys
import zipfile


ROOT = Path(__file__).resolve().parents[1]
DATASETS = (
    "add_gb_builtaddress", "add_gb_prebuildaddress", "add_gb_royalmailaddress",
    "add_isl_builtaddress", "add_isl_prebuildaddress", "add_isl_royalmailaddress",
)


def identifier(value):
    if not re.fullmatch(r"[a-z_][a-z0-9_]*", value):
        raise ValueError(f"Invalid SQL identifier: {value!r}")
    return f'"{value}"'


def literal(value):
    return "'" + str(value).replace("'", "''") + "'"


def psql_command():
    return [
        "docker", "compose", "-f", str(ROOT / "compose.yaml"), "exec", "-T",
        "postgres", "psql", "-X", "-U", "postgres", "-d", "address_lookup",
        "-v", "ON_ERROR_STOP=1",
    ]


def query(sql):
    result = subprocess.run(
        psql_command() + ["-At", "-c", sql], cwd=ROOT, check=True,
        stdout=subprocess.PIPE, text=True,
    )
    return json.loads(result.stdout)


def read_downloads(directory):
    if not directory.name.isdecimal() or not directory.parent.name.isdecimal():
        raise ValueError("Expected a downloads/<package ID>/<version ID> directory")
    records = []
    for dataset in DATASETS:
        summary = json.loads((directory / f"{dataset}_orderSummary.json").read_text())
        if summary.get("featureName") != dataset.replace("_", "-"):
            raise ValueError(f"Order summary is for a different dataset: {dataset}")
        count = summary.get("recordCount")
        if type(count) is not int or count <= 0:
            raise ValueError(f"Invalid recordCount for {dataset}")
        target = datetime.date.fromisoformat(summary["validToDate"]).isoformat()
        archive_path = directory / f"{dataset}.zip"
        with zipfile.ZipFile(archive_path) as archive:
            member = f"{dataset}.csv"
            if archive.namelist().count(member) != 1:
                raise ValueError(f"Expected exactly one {member} in {archive_path}")
            with archive.open(member) as source:
                header = next(csv.reader([source.readline().decode("utf-8-sig").strip()]))
            if not header or len(header) != len(set(header)):
                raise ValueError(f"Invalid CSV header for {dataset}")
            for column in header:
                identifier(column)
            records.append({
                "dataset": dataset, "summary": summary, "target": target,
                "archive": archive_path, "header": header,
                "size": archive.getinfo(member).file_size,
            })
    if len({record["target"] for record in records}) != 1:
        raise ValueError("Order summaries have different target dates")
    return records


def check_contracts(records, contracts):
    by_dataset = {contract["dataset"]: contract for contract in contracts}
    if set(by_dataset) != set(DATASETS) or not all(c["enabled"] for c in contracts):
        raise ValueError("Apply current Flyway migrations first; all six datasets must be enabled")
    for record in records:
        dataset = record["dataset"]
        contract = by_dataset[dataset]
        summary = record["summary"]
        identifier(contract["active_table"])
        if summary.get("schemaVersion") != contract["version"]:
            raise ValueError(f"Schema version mismatch for {dataset}")
        if summary.get("crs", "").rsplit("/", 1)[-1] != str(contract["srid"]):
            raise ValueError(f"CRS mismatch for {dataset}")
        if record["header"] != contract["columns"]:
            raise ValueError(f"CSV header does not match active table for {dataset}")
        record["table"] = contract["active_table"]
        record["srid"] = contract["srid"]


def dataset_sql(record, release):
    dataset = record["dataset"]
    table = identifier(record["table"])
    stage = f"os_stage_full.{table}"
    columns = ",".join(identifier(column) for column in record["header"])
    expected = record["summary"]["recordCount"]
    before = f"""
\\echo Loading {dataset}: expected {expected} rows
DO $empty$
BEGIN
    IF to_regclass({literal(stage)}) IS NOT NULL THEN
        IF EXISTS (SELECT 1 FROM {stage} LIMIT 1) THEN
            RAISE EXCEPTION 'FULL staging table {stage} already contains data; refusing to overwrite it';
        END IF;
        DROP TABLE {stage};
    END IF;
END
$empty$;
CREATE TABLE {stage} (LIKE os_data.{table} EXCLUDING ALL);
ALTER TABLE {stage} ALTER COLUMN release_id SET DEFAULT {literal(release)};
ALTER TABLE {stage} ALTER COLUMN geometry TYPE text;
COPY {stage} ({columns}) FROM STDIN
WITH (FORMAT csv, HEADER match, FORCE_NULL ({columns}));
"""
    after = f"""
ALTER TABLE {stage} ALTER COLUMN release_id DROP DEFAULT;
SELECT os_ingest.build_full_geometry({literal(stage)}::regclass, {record["srid"]});
DO $check$
DECLARE actual bigint;
BEGIN
    SELECT count(*) INTO actual FROM {stage};
    IF actual <> {expected} THEN
        RAISE EXCEPTION 'Row count mismatch for {dataset}: expected %, loaded %', {expected}, actual;
    END IF;
END
$check$;
INSERT INTO os_stage.import_ledger(release_id, dataset, file, rows)
VALUES ({literal(release)}, {literal(dataset)}, {literal(dataset + ".csv")}, {expected});
\\echo Validated {dataset}
"""
    return before, after


def import_release(records, package, version):
    release = f"local-full-{package}-{version}"
    manifest = [
        {"dataset": r["dataset"], "file": r["dataset"] + ".csv",
         "rows": r["summary"]["recordCount"]} for r in records
    ]
    target = records[0]["target"]
    opening = f"""
SET statement_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
BEGIN;
SET LOCAL lock_timeout = '60s';
SELECT pg_advisory_xact_lock(os_ingest.import_lock_key());
DO $check$
BEGIN
    IF EXISTS (SELECT 1 FROM os_data.release_history WHERE release_id = {literal(release)}) THEN
        RAISE EXCEPTION 'Release is already imported';
    END IF;
    IF EXISTS (SELECT 1 FROM os_data.release_history WHERE target::date > {literal(target)}::date) THEN
        RAISE EXCEPTION 'Release is older than the active data';
    END IF;
END
$check$;
INSERT INTO os_stage.data_package_manifest
    (release_id, mode, target, package_id, version_id, datasets)
VALUES ({literal(release)}, 'FULL', {literal(target)}, {literal(package)},
        {literal(version)}, {literal(json.dumps(manifest))}::jsonb);
"""
    # A single transaction includes COPY, validation, indexes and promotion.
    # Closing stdin before COMMIT also rolls back a corrupt ZIP or interrupted stream.
    process = subprocess.Popen(psql_command() + ["-f", "-"], cwd=ROOT, stdin=subprocess.PIPE)
    try:
        process.stdin.write(opening.encode())
        for record in records:
            before, after = dataset_sql(record, release)
            process.stdin.write(before.encode())
            with zipfile.ZipFile(record["archive"]) as archive:
                with archive.open(record["dataset"] + ".csv") as source:
                    copied = 0
                    next_progress = 10
                    last = b""
                    while chunk := source.read(1024 * 1024):
                        process.stdin.write(chunk)
                        copied += len(chunk)
                        last = chunk[-1:]
                        progress = copied * 100 // record["size"]
                        if progress >= next_progress:
                            print(f'{record["dataset"]}: streamed {progress}%', flush=True)
                            next_progress += 10
                    if last != b"\n":
                        process.stdin.write(b"\n")
            process.stdin.write(b"\\.\n")
            process.stdin.write(after.encode())
        process.stdin.write(f"""
\\echo Building indexes and validating primary keys
CALL os_ingest.build_indexes({literal(release)});
\\echo Promoting the completed release
CALL os_ingest.promote({literal(release)});
UPDATE os_data.release_history SET applied_at = clock_timestamp()
WHERE release_id = {literal(release)};
COMMIT;
""".encode())
        process.stdin.close()
        code = process.wait()
        if code:
            raise RuntimeError(f"Database import failed (psql exit {code}); transaction rolled back")
    except BaseException:
        if not process.stdin.closed:
            try:
                process.stdin.close()
            except BrokenPipeError:
                pass
        process.wait()
        raise
    for record in records:
        subprocess.run(
            psql_command() + ["-c", f'VACUUM (ANALYZE) os_data.{identifier(record["table"])};'],
            cwd=ROOT, check=True,
        )
    print(f"Imported and promoted {release}. Dashboard history now contains real data.", flush=True)
    return release


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--confirm", required=True, choices=["address_lookup"])
    parser.add_argument("--mode", required=True, choices=["FULL"],
                        help="Confirm the OS publication is FULL, not a COU")
    args = parser.parse_args()
    directory = args.directory.resolve()
    records = read_downloads(directory)
    contracts = query("""
SELECT json_agg(json_build_object(
    'dataset', c.dataset, 'version', c.version, 'enabled', c.enabled,
    'active_table', c.active_table, 'srid', g.srid,
    'columns', (SELECT json_agg(a.attname ORDER BY a.attnum) FROM pg_attribute a
        WHERE a.attrelid = format('os_data.%I', c.active_table)::regclass
        AND a.attnum > 0 AND NOT a.attisdropped AND a.attname <> 'release_id')
))
FROM os_control.schema_contract c
JOIN public.geometry_columns g ON g.f_table_schema = 'os_data'
    AND g.f_table_name = c.active_table AND g.f_geometry_column = 'geometry'
""")
    check_contracts(records, contracts)
    if not query("SELECT to_json(to_regprocedure('os_ingest.build_full_geometry(regclass,integer)') IS NOT NULL)"):
        raise ValueError("Apply migration V2026.018 before importing")
    required = sum(record["size"] for record in records) * 4
    free = int(subprocess.check_output(
        ["docker", "compose", "-f", str(ROOT / "compose.yaml"), "exec", "-T", "postgres",
         "sh", "-c", "df -Pk /var/lib/postgresql | awk 'NR == 2 {print $4}'"],
        cwd=ROOT, text=True,
    ).strip()) * 1024
    if free < required:
        raise ValueError(f"Insufficient Docker disk space: need at least {required // 2**30} GiB free")
    print(f'Importing {sum(r["summary"]["recordCount"] for r in records):,} source rows '
          f'from {directory.parent.name}/{directory.name}; no ZIP extraction required.', flush=True)
    import_release(records, directory.parent.name, directory.name)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, RuntimeError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        print(f"Local FULL import failed: {error}", file=sys.stderr)
        sys.exit(1)
