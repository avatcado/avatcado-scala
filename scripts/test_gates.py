#!/usr/bin/env python3
import hashlib
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch
from zipfile import BadZipFile, ZipFile

import verify_core
from verify_package import (
    MODULE,
    PREFIX,
    ROOT,
    VERSION,
    bundle,
    verify_jar,
    verify_reports,
    verify_scm,
)


class CoreInputTest(unittest.TestCase):
    def test_published_sdk_and_examples_use_the_avatcado_repository(self):
        for file in ("README.md", "build.sbt", "examples/build.sbt"):
            with self.subTest(file=file):
                text = (ROOT / file).read_text()
                self.assertIn('"Avatcado" at "https://www.avatcado.com/maven"', text)
        self.assertIn('ThisBuild / pomIncludeRepository := (_ => false)', (ROOT / "build.sbt").read_text())

    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.repo = self.root / "repository"
        self.output = self.root / "verified"
        catalog = {}
        for relative in verify_core.FILES:
            data = f"synthetic {relative}".encode()
            artifact = self.repo / relative
            artifact.parent.mkdir(parents=True, exist_ok=True)
            artifact.write_bytes(data)
            catalog[relative] = hashlib.sha256(data).hexdigest()
        approved = patch.object(verify_core, "pins", return_value=catalog)
        approved.start()
        self.addCleanup(approved.stop)

    def _download(self, replies, relative=verify_core.BINARY):
        from unittest.mock import Mock

        clients = []
        for status, location, data in replies:
            response = Mock(status=status)
            response.getheader.side_effect = lambda name, default=None, url=location: (
                url if name.lower() == "location" else default
            )
            response.read.return_value = data
            client = Mock()
            client.getresponse.return_value = response
            clients.append(client)
        with patch.object(verify_core.http.client, "HTTPSConnection", side_effect=clients) as connect:
            try:
                result = verify_core.download(relative)
            finally:
                for client in clients[:connect.call_count]:
                    client.close.assert_called_once_with()
            return result, [call.args[0] for call in connect.call_args_list], clients

    def test_release_download_uses_only_the_pinned_route_without_credentials(self):
        for relative in verify_core.FILES:
            with self.subTest(relative=relative):
                github = "https://github.com/avatcado/avatcado-java/releases/download/v0.1.0/" + Path(relative).name
                cdn = "https://release-assets.githubusercontent.com"
                path = "/github-production-release-asset/1503244227/039761c3-527c-4746-93a4-4a12dac8a6ac?sig=test%2Bfixture"
                body = (self.repo / relative).read_bytes()
                result, hosts, clients = self._download([
                    (307, github, b""),
                    (302, cdn + path, b""),
                    (200, None, body),
                ], relative)
                self.assertEqual(result, body)
                self.assertEqual(hosts, ["www.avatcado.com", "github.com", "release-assets.githubusercontent.com"])
                clients[0].request.assert_called_once_with("GET", "/maven/" + relative)
                clients[1].request.assert_called_once_with("GET", github.removeprefix("https://github.com"))
                clients[2].request.assert_called_once_with("GET", path)

    def test_release_download_rejects_ambiguous_destinations_and_oversized_content(self):
        github = "https://github.com/avatcado/avatcado-java/releases/download/v0.1.0/avatcado-jvm-core-0.1.0.jar"
        cdn = ("https://release-assets.githubusercontent.com/github-production-release-asset/"
               "1503244227/039761c3-527c-4746-93a4-4a12dac8a6ac?sig=private-query")
        first = (307, github, b"")
        second = (302, cdn, b"")
        for location in [
            None, github + "#bad", github + "?query", github.replace("/v0.1.0/", "/latest/"),
            github.replace("https:", "http:"), github.replace("/avatcado/", "/another/"),
        ]:
            with self.subTest(location=location):
                with self.assertRaises(RuntimeError):
                    self._download([(307, location, b"")])
        for location in [
            None, github, cdn + "#bad", cdn.replace("https:", "http:"),
            cdn.replace(".com/", ".com.example/"), cdn.replace(".com/", ".com:443/"),
            cdn.replace("https://", "https://user@"), cdn.replace("1503244227", "99"),
            cdn.replace("039761c3-", "../"), cdn + "\r\nLocation: forged",
        ]:
            with self.subTest(second_hop=True):
                with self.assertRaises(RuntimeError) as rejected:
                    self._download([first, (302, location, b"")])
                self.assertNotIn("private-query", str(rejected.exception))
        for replies in [
            [(200, None, b"unreviewed")], [(429, None, b"")],
            [first, second, second], [first, second, (200, None, bytes(verify_core.LIMIT + 1))],
        ]:
            with self.assertRaises(RuntimeError):
                self._download(replies)
        with self.assertRaises(RuntimeError):
            self._download([], "../different.jar")

    def test_digest_required_before_staging_or_using_a_gateway(self):
        verify_core.stage(self.output, self.repo)
        verify_core.verify_repository(self.output)
        jar = self.output / verify_core.BINARY
        verify_core.verify_gateway(jar.parent)
        jar.write_bytes(b"modified")
        with self.assertRaises(RuntimeError):
            verify_core.verify_gateway(jar.parent)
        with self.assertRaises(RuntimeError):
            verify_core.verify_repository(self.output)

    def test_bad_sources_never_produce_a_repository(self):
        for relative in verify_core.FILES:
            artifact = self.repo / relative
            saved = artifact.read_bytes()
            artifact.write_bytes(b"modified")
            with self.assertRaises(RuntimeError):
                verify_core.stage(self.output, self.repo)
            self.assertFalse(self.output.exists())
            artifact.write_bytes(saved)
        jar = self.repo / verify_core.BINARY
        copied = self.root / "untrusted.jar"
        jar.rename(copied)
        jar.symlink_to(copied)
        with self.assertRaises(RuntimeError):
            verify_core.stage(self.output, self.repo)

    def test_registry_mode_requires_the_same_independent_checks(self):
        with patch.object(verify_core, "download", return_value=b"unexpected"):
            with self.assertRaises(RuntimeError):
                verify_core.stage(self.output)
            self.assertFalse(self.output.exists())
        with patch.object(
            verify_core, "download", side_effect=lambda name: (self.repo / name).read_bytes()
        ):
            verify_core.stage(self.output)
        verify_core.verify_repository(self.output)

    def test_only_one_core_build_and_an_independent_check_before_sbt(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text()
        build, _, matrix = workflow.partition("\n  test:\n")
        self.assertIn("name: Verify JVM core", build)
        self.assertIn("needs: core", matrix)
        self.assertNotIn("mvn ", matrix)
        self.assertNotIn("--central", matrix)
        artifact = "verified-jvm-core-${{ github.run_id }}-${{ github.run_attempt }}"
        self.assertIn(artifact, build)
        self.assertIn(artifact, matrix)
        self.assertIn("digest-mismatch: error", matrix)
        recheck = matrix.index('verify_core.py --source "$RUNNER_TEMP/core-download"')
        self.assertLess(matrix.index("actions/download-artifact@"), recheck)
        self.assertLess(recheck, matrix.index("scripts/sbt "))

    def test_downloaded_core_needs_all_three_pins_and_a_fresh_repository(self):
        verify_core.stage(self.output, self.repo)
        (self.output / "extra.jar").write_bytes(b"untrusted")
        fresh = self.root / "job"
        verify_core.stage(fresh, self.output)
        self.assertEqual(
            {path.relative_to(fresh).as_posix() for path in fresh.rglob("*") if path.is_file()},
            set(verify_core.FILES),
        )
        with self.assertRaises(RuntimeError):
            verify_core.stage(fresh, self.output)
        for relative in verify_core.FILES:
            with self.subTest(relative=relative):
                artifact = self.output / relative
                saved = artifact.read_bytes()
                artifact.unlink()
                with self.assertRaises(RuntimeError):
                    verify_core.stage(self.root / "incomplete", self.output)
                self.assertFalse((self.root / "incomplete").exists())
                artifact.write_bytes(saved)

    def test_unexpected_gateway_artifacts_and_mutable_paths_fail(self):
        jar = self.repo / verify_core.BINARY
        extra = jar.parent / "avatcado-jvm-core-0.1.1.jar"
        extra.write_bytes(jar.read_bytes())
        with self.assertRaises(RuntimeError):
            verify_core.verify_gateway(jar.parent)
        alias = self.root / "core.jar"
        alias.symlink_to(jar)
        with self.assertRaises(RuntimeError):
            verify_core.verify_binary(alias)


class Evidence(unittest.TestCase):
    def test_scm_requires_one_exact_repository_and_both_connections(self):
        project = ET.fromstring("""
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <scm>
                <url>https://github.com/avatcado/avatcado-scala</url>
                <connection>scm:git:https://github.com/avatcado/avatcado-scala.git</connection>
                <developerConnection>scm:git:ssh://git@github.com/avatcado/avatcado-scala.git</developerConnection>
              </scm>
            </project>
        """)
        verify_scm(project)
        for field in ("url", "connection", "developerConnection"):
            for change in ("missing", "empty", "wrong project", "duplicate", "wrong namespace"):
                with self.subTest(field=field, change=change):
                    candidate = ET.fromstring(ET.tostring(project))
                    scm = candidate.find("{*}scm")
                    element = scm.find("{*}" + field)
                    if change == "missing":
                        scm.remove(element)
                    elif change == "empty":
                        element.text = ""
                    elif change == "wrong project":
                        element.text = element.text.replace("avatcado-scala", "other")
                    elif change == "duplicate":
                        scm.append(element)
                    else:
                        element.tag = "{urn:other}" + field
                    with self.assertRaisesRegex(RuntimeError, field):
                        verify_scm(candidate)
        project.append(project[0])
        with self.assertRaisesRegex(RuntimeError, "SCM"):
            verify_scm(project)
        project.clear()
        with self.assertRaisesRegex(RuntimeError, "SCM"):
            verify_scm(project)

    def test_maven_layout_only_and_reproducible_archive(self):
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            repo = root / "repo"
            folder = repo / "com/avatcado" / MODULE / VERSION
            folder.mkdir(parents=True)
            names = []
            for suffix in (".jar", ".pom", "-sources.jar", "-javadoc.jar"):
                artifact = folder / (PREFIX + suffix)
                artifact.write_bytes(suffix.encode())
                names.append(artifact.relative_to(repo).as_posix())
            first = bundle(repo, root / "one")
            second = bundle(repo, root / "two")
            self.assertEqual(first.name, "avatcado-scala-0.1.0.zip")
            self.assertEqual(first.read_bytes(), second.read_bytes())
            with ZipFile(first) as archive:
                self.assertEqual(archive.namelist(), sorted(names))
            (folder / "extra.jar").write_bytes(b"unexpected")
            with self.assertRaises(RuntimeError):
                bundle(repo, root / "three")

    def test_readme_matches_compiled_checkout(self):
        source = (ROOT / "examples/checkout/src/main/scala/Checkout.scala").read_text()
        example = source.split("\nobject Checkout:")[0].strip()
        self.assertIn("```scala\n" + example + "\n```", (ROOT / "README.md").read_text())

    def test_substituted_response_checks(self):
        with tempfile.TemporaryDirectory() as work:
            for name in ("ClientSuite", "ContractSuite", "ResponseSuite"):
                suite = ET.Element("testsuite", errors="0", failures="0", skipped="0", tests="60")
                for index in range(60):
                    ET.SubElement(suite, "testcase", name=f"substitute-{index}")
                report = Path(work) / f"TEST-com.avatcado.scalasdk.{name}.xml"
                ET.ElementTree(suite).write(report)
            with self.assertRaisesRegex(RuntimeError, "Response"):
                verify_reports(Path(work))

    def test_missing_suite(self):
        with tempfile.TemporaryDirectory() as work:
            with self.assertRaises(FileNotFoundError):
                verify_reports(Path(work))

    def test_skipped_test(self):
        with tempfile.TemporaryDirectory() as work:
            report = Path(work) / "TEST-com.avatcado.scalasdk.ClientSuite.xml"
            report.write_text('<testsuite errors="0" failures="0" skipped="1" tests="9"/>')
            with self.assertRaises(RuntimeError):
                verify_reports(Path(work))

    def test_corrupt_or_empty_jar(self):
        with tempfile.TemporaryDirectory() as work:
            jar = Path(work) / "client.jar"
            jar.write_bytes(b"damaged")
            with self.assertRaises(BadZipFile):
                verify_jar(jar, [])
            with ZipFile(jar, "w"):
                pass
            with self.assertRaises(RuntimeError):
                verify_jar(jar, ["AvatcadoClient.class"])


if __name__ == "__main__":
    unittest.main()
