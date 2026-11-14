"""Repository cache/timeout protocol fixtures only; invokes no build or workload."""
import copy
import json
from pathlib import Path
import tempfile
import unittest

import benchmark
import workload_cache as cache
import workload_smoke


class RepositoryCacheTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.records = {}
        for name in ("repository_cache", "repo_contents_cache"):
            path = self.root / name
            path.mkdir()
            (path / "nested").mkdir()
            (path / "nested/file").write_bytes(b"captured repository bytes")
            (path / "link").symlink_to("nested/file")
            self.records[name] = cache.capture(path, self.root / (name + ".jsonl"))
        self.run = self.root / "fresh"
        self.command = {"argv": ["--" + flag + "=" + record["identity"]["path"]
                                  for flag, record in self.records.items()]
                       + ["--disk_cache=" + str(self.run / "disk-cache"),
                          "--output_user_root=" + str(self.run / "user")],
                        "create_new_directories": [str(self.run / "tmp"), str(self.run / "disk-cache")]}
        self.manifest = {"shared_repository_caches": self.records}

    def test_verified_baseline_permits_additions_and_timestamp_changes(self):
        path = Path(self.records["repository_cache"]["identity"]["path"])
        (path / "additional").write_bytes(b"new fetched repository")
        (path / "nested/file").touch()
        result = cache.validate_registration(self.manifest, self.command, self.run)
        self.assertEqual(result["repository_cache"]["verified_baseline_entries"], 3)
        self.assertTrue(result["repository_cache"]["additions_allowed"])

    def test_changed_bytes_missing_file_and_symlink_are_rejected(self):
        path = Path(self.records["repository_cache"]["identity"]["path"])
        item = path / "nested/file"
        for mutation in ("bytes", "missing", "symlink"):
            with self.subTest(mutation=mutation):
                if item.exists() or item.is_symlink():
                    item.unlink()
                if mutation == "bytes":
                    item.write_bytes(b"changed")
                elif mutation == "symlink":
                    item.symlink_to(self.root / "external")
                with self.assertRaises((ValueError, FileNotFoundError)):
                    cache.verify(self.records["repository_cache"])

    def test_root_alias_or_replacement_is_rejected(self):
        record = copy.deepcopy(self.records["repository_cache"])
        path = Path(record["identity"]["path"])
        alias = self.root / "alias"
        alias.symlink_to(path, target_is_directory=True)
        record["identity"]["path"] = str(alias)
        with self.assertRaisesRegex(ValueError, "canonical"):
            cache.verify(record)
        record = copy.deepcopy(self.records["repository_cache"])
        record["identity"]["inode"] += 1
        with self.assertRaisesRegex(ValueError, "identity"):
            cache.verify(record)

    def test_modified_inventory_and_escaping_paths_are_rejected(self):
        record = copy.deepcopy(self.records["repository_cache"])
        path = Path(record["inventory"])
        path.write_text(json.dumps({"path": "../outside", "kind": "file"}) + "\n")
        with self.assertRaisesRegex(ValueError, "digest"):
            cache.verify(record)
        record["inventory_sha256"] = benchmark.sha(path)
        with self.assertRaisesRegex(ValueError, "escapes"):
            cache.verify(record)

    def test_shared_action_cache_or_changed_flags_are_rejected(self):
        for mutation in ("extra", "disk", "repo", "create"):
            manifest, command = copy.deepcopy(self.manifest), copy.deepcopy(self.command)
            with self.subTest(mutation=mutation):
                if mutation == "extra":
                    manifest["shared_repository_caches"]["disk_cache"] = self.records["repository_cache"]
                elif mutation == "disk":
                    command["argv"][-2] = "--disk_cache=" + str(self.root / "prior-actions")
                elif mutation == "repo":
                    command["argv"][0] += "/other"
                else:
                    command["create_new_directories"].append(str(self.run / "repo-cache"))
                with self.assertRaises(ValueError):
                    cache.validate_registration(manifest, command, self.run)

    def test_legacy_manifest_uses_900_seconds_and_no_shared_cache(self):
        self.assertEqual(workload_smoke.build_timeout({}), 900)
        self.assertEqual(cache.validate_registration({}, {}, self.run), {})

    def test_timeout_requires_integer_bound_and_protocol_agreement(self):
        for value in (True, 0, -1, 3601, "3600", 3600.0, None):
            with self.subTest(value=value), self.assertRaises(ValueError):
                workload_smoke.build_timeout({"build_timeout_seconds": value})
        with self.assertRaisesRegex(ValueError, "protocol"):
            workload_smoke.build_timeout({"build_timeout_seconds": 3600})
        self.assertEqual(workload_smoke.build_timeout({"build_timeout_seconds": 3600,
            "capability_protocol": {"resource_envelope": {"build_timeout_seconds": 3600}}}), 3600)


if __name__ == "__main__":
    unittest.main()
