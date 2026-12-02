import importlib.util
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import csv
import os
import subprocess
import zipfile
from unittest.mock import patch


spec = importlib.util.spec_from_file_location(
    "import_local_full", Path(__file__).with_name("import-local-full.py"))
loader = importlib.util.module_from_spec(spec)
spec.loader.exec_module(loader)


class LocalFullImportTest(unittest.TestCase):
    def downloads(self, root):
        directory = Path(root) / "26088" / "156053"
        directory.mkdir(parents=True)
        for dataset in loader.DATASETS:
            (directory / f"{dataset}_orderSummary.json").write_text(json.dumps({
                "featureName": dataset.replace("_", "-"), "recordCount": 1,
                "validToDate": "2026-11-19", "schemaVersion": "3.0",
                "crs": "http://www.opengis.net/def/crs/EPSG/0/27700",
            }))
            with zipfile.ZipFile(directory / f"{dataset}.zip", "w") as archive:
                archive.writestr(f"{dataset}.csv", "uprn,geometry\n1,POINT(1 2)\n")
        return directory

    def test_reads_all_six_without_extracting(self):
        with TemporaryDirectory() as root:
            records = loader.read_downloads(self.downloads(root))
            self.assertEqual(6, len(records))
            self.assertEqual(["uprn", "geometry"], records[0]["header"])

    def test_rejects_mismatched_dates(self):
        with TemporaryDirectory() as root:
            directory = self.downloads(root)
            summary = directory / f"{loader.DATASETS[0]}_orderSummary.json"
            data = json.loads(summary.read_text())
            data["validToDate"] = "2026-11-18"
            summary.write_text(json.dumps(data))
            with self.assertRaisesRegex(ValueError, "different target dates"):
                loader.read_downloads(directory)

    def test_rejects_disabled_contracts(self):
        with self.assertRaisesRegex(ValueError, "all six"):
            loader.check_contracts([], [])

    def test_rejects_invalid_identifiers(self):
        with self.assertRaises(ValueError):
            loader.identifier("table; DROP TABLE other")
        self.assertEqual('"number"', loader.identifier("number"))

    def test_copy_checks_count_and_builds_geometry(self):
        record = {
            "dataset": "add_gb_builtaddress", "table": "add_gb_builtaddress",
            "header": ["uprn", "geometry"], "summary": {"recordCount": 123}, "srid": 27700,
        }
        before, after = loader.dataset_sql(record, "local-full-26088-156053")
        self.assertIn("HEADER match", before)
        self.assertIn('FORCE_NULL ("uprn","geometry")', before)
        self.assertIn("actual <> 123", after)
        self.assertIn("build_full_geometry", after)
        self.assertNotIn("release_history", after)


@unittest.skipUnless(os.environ.get("LOCAL_FULL_IMPORT_IT") == "true",
                     "Set LOCAL_FULL_IMPORT_IT=true with Docker running")
class LocalFullImportIntegrationTest(unittest.TestCase):
    def test_promotes_all_six_and_rolls_back_an_incomplete_release(self):
        database = "address_lookup_local_full_test"
        docker = ["docker", "compose", "-f", str(loader.ROOT / "compose.yaml"), "exec", "-T", "postgres"]
        original = loader.psql_command
        command = original()
        command[command.index("-d") + 1] = database
        subprocess.run(docker + ["createdb", "-U", "postgres", database], check=True)
        try:
            schema = subprocess.check_output(
                docker + ["pg_dump", "-U", "postgres", "-s", "--exclude-table=os_stage_full.*",
                          "--exclude-table=os_prev.*", "address_lookup"])
            subprocess.run(command, input=schema, check=True, stdout=subprocess.DEVNULL)
            contracts = subprocess.check_output(docker + [
                "pg_dump", "-U", "postgres", "-a", "-t", "os_control.schema_contract",
                "-t", "os_control.index_definition", "address_lookup"])
            subprocess.run(command, input=contracts, check=True, stdout=subprocess.DEVNULL)
            with patch.object(loader, "psql_command", return_value=command), TemporaryDirectory() as root:
                directory = Path(root) / "26088" / "156053"
                directory.mkdir(parents=True)
                expected = {}
                for dataset in loader.DATASETS:
                    fixture = loader.ROOT / "address-lookup-api/src/test/resources/seed-csv" / f"{dataset}.csv"
                    with fixture.open() as source:
                        expected[dataset] = len(list(csv.DictReader(source)))
                    (directory / f"{dataset}_orderSummary.json").write_text(json.dumps({
                        "featureName": dataset.replace("_", "-"),
                        "recordCount": expected[dataset], "validToDate": "2026-11-19",
                    }))
                    with zipfile.ZipFile(directory / f"{dataset}.zip", "w") as archive:
                        archive.write(fixture, f"{dataset}.csv")
                records = loader.read_downloads(directory)
                for record in records:
                    dataset = record["dataset"]
                    record["table"] = dataset + ("_v2" if "royalmail" in dataset else "")
                    record["srid"] = 27700 if "_gb_" in dataset else 4258
                release = loader.import_release(records, "26088", "156053")
                actual = loader.query(
                    f"SELECT row_counts FROM os_data.release_history WHERE release_id = {loader.literal(release)}")
                self.assertEqual(expected, actual)
                self.assertEqual(0, loader.query(
                    "SELECT count(*) FROM os_data.add_gb_builtaddress "
                    "WHERE ST_SRID(geometry) <> 27700 "
                    "OR ST_X(geometry) <> easting::double precision "
                    "OR ST_Y(geometry) <> northing::double precision"))
                # A subsequent incomplete load cannot replace active tables or invent history.
                records[0]["summary"]["recordCount"] += 1
                with self.assertRaises((RuntimeError, BrokenPipeError)):
                    loader.import_release(records, "26088", "156054")
                self.assertEqual(1, loader.query("SELECT count(*) FROM os_data.release_history"))
                self.assertEqual(1, loader.query("SELECT count(*) FROM os_stage.data_package_manifest"))
                self.assertEqual(0, loader.query(
                    "SELECT count(*) FROM pg_tables WHERE schemaname = 'os_stage_full'"))
                # Matching row totals are insufficient: duplicate keys must also roll back.
                dataset = records[0]["dataset"]
                fixture = loader.ROOT / "address-lookup-api/src/test/resources/seed-csv" / f"{dataset}.csv"
                lines = fixture.read_text().splitlines(keepends=True)
                with zipfile.ZipFile(records[0]["archive"], "w") as archive:
                    archive.writestr(f"{dataset}.csv", "".join(lines + lines[1:]))
                with self.assertRaises((RuntimeError, BrokenPipeError)):
                    loader.import_release(records, "26088", "156055")
                self.assertEqual(1, loader.query("SELECT count(*) FROM os_data.release_history"))
                self.assertEqual(expected, loader.query(
                    f"SELECT row_counts FROM os_data.release_history WHERE release_id = {loader.literal(release)}"))
        finally:
            subprocess.run(docker + ["dropdb", "-U", "postgres", database], check=True)


if __name__ == "__main__":
    unittest.main()
