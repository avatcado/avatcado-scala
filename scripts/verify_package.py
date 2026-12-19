#!/usr/bin/env python3
"""Check all test evidence, assemble local artifacts and run clean consumer builds."""

import argparse
import hashlib
import os
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

import verify_core

ROOT = Path(__file__).resolve().parents[1]
MODULE = "avatcado-scala_3"
VERSION = "0.1.0"
BINARY = ROOT / "target/scala-3.3.8"
PREFIX = f"{MODULE}-{VERSION}"


RESPONSE_CHECKS = {
    "observer failures cannot strand a successful write",
    "synchronous and asynchronous transport failures have the same retry policy",
    "typed HTTP errors survive malformed optional fields",
    "invalid provenance never becomes a negative registration",
    "completed and queued batches account for every input including duplicates",
    "webhook management requires trustworthy confirmation and valid attempt details",
    "unknown source status stays inspectable without formatting sensitive text",
}


def verify_reports(reports):
    for suite, minimum in (("ClientSuite", 9), ("ContractSuite", 54), ("ResponseSuite", len(RESPONSE_CHECKS))):
        file = reports / f"TEST-com.avatcado.scalasdk.{suite}.xml"
        report = ET.parse(file).getroot()
        result = report.attrib
        if suite == "ResponseSuite" and not RESPONSE_CHECKS.issubset({case.get("name") for case in report.findall("testcase")}):
            raise RuntimeError("Missing Scala Response checks")
        if int(result["tests"]) < minimum or any(int(result[k]) for k in ("skipped", "errors", "failures")):
            raise RuntimeError(f"Incomplete or failed tests in {suite}")


def verify_jar(path, required):
    with zipfile.ZipFile(path) as jar:
        if jar.testzip() is not None or any(name not in jar.namelist() for name in required):
            raise RuntimeError(f"Incomplete artifact {path.name}")
        if any(name.endswith((".key", ".pem", ".env")) for name in jar.namelist()):
            raise RuntimeError(f"Forbidden file in {path.name}")


def core_repository():
    return Path(os.environ.get("AVATCADO_CORE_REPOSITORY") or ROOT / ".build/core")


def verify_scm(descriptor):
    """Require the published POM to identify the reviewed source repository."""
    namespace = "{http://maven.apache.org/POM/4.0.0}"
    blocks = descriptor.findall("{*}scm")
    if len(blocks) != 1 or blocks[0].tag != namespace + "scm":
        raise RuntimeError("Expected one Maven SCM declaration")
    repository = "https://github.com/avatcado/avatcado-scala"
    expected = {
        "url": repository,
        "connection": f"scm:git:{repository}.git",
        "developerConnection": "scm:git:ssh://git@github.com/avatcado/avatcado-scala.git",
    }
    for field, value in expected.items():
        nodes = blocks[0].findall("{*}" + field)
        if len(nodes) != 1 or nodes[0].tag != namespace + field or len(nodes[0]) or nodes[0].text != value:
            raise RuntimeError(f"Missing or incorrect Maven SCM {field}")


def assemble():
    verify_core.verify_repository(core_repository())
    verify_reports(ROOT / "target/test-reports")
    repo = ROOT / "target/repository"
    target = repo / "com/avatcado" / MODULE / VERSION
    target.mkdir(parents=True, exist_ok=True)
    metadata = BINARY / f"{PREFIX}.pom"
    descriptor = ET.parse(metadata).getroot()
    if descriptor.findtext("{*}artifactId") != MODULE or descriptor.findtext("{*}version") != VERSION:
        raise RuntimeError("Unexpected Scala coordinates")
    verify_scm(descriptor)
    dependencies = {item.findtext("{*}artifactId") for item in descriptor.findall("{*}dependencies/{*}dependency")
                    if item.findtext("{*}scope") != "test"}
    if dependencies != {"scala3-library_3", "avatcado-jvm-core"}:
        raise RuntimeError("Unexpected runtime dependencies")
    shutil.copyfile(metadata, target / metadata.name)
    files = {".jar": ["META-INF/LICENSE", "com/avatcado/scalasdk/AvatcadoClient.class",
                      "com/avatcado/scalasdk/AvatcadoClient.tasty"],
             "-javadoc.jar": ["index.html", "com/avatcado/scalasdk/AvatcadoClient.html"],
             "-sources.jar": ["com/avatcado/scalasdk/Client.scala"]}
    for suffix, required in files.items():
        jar = BINARY / (PREFIX + suffix)
        verify_jar(jar, required)
        shutil.copyfile(jar, target / jar.name)
        print(jar.name, hashlib.sha256(jar.read_bytes()).hexdigest(), flush=True)
    with zipfile.ZipFile(BINARY / (PREFIX + ".jar")) as package:
        if any("GatewayCheck" in name or "Suite.class" in name for name in package.namelist()):
            raise RuntimeError("Test code leaked into the public package")
    gateway = ROOT / "target/gateway"
    gateway.mkdir(exist_ok=True)
    jars = [Path(p) for p in (ROOT / "target/runtime-classpath.txt").read_text().splitlines()]
    names = {path.name for path in jars}
    if len(jars) != 6 or not {PREFIX + ".jar", PREFIX + "-tests.jar"}.issubset(names):
        raise RuntimeError("Unexpected gateway classpath")
    for path in jars:
        verify_jar(path, [])
        shutil.copyfile(path, gateway / path.name)
    verify_core.verify_gateway(gateway)
    verify_jar(gateway / (PREFIX + "-tests.jar"), ["com/avatcado/scalasdk/GatewayCheck.class"])
    if {p.name for p in gateway.iterdir()} != names:
        raise RuntimeError("Run a clean build to remove stale gateway dependencies")
    return repo


def verify_consumers(repo):
    with tempfile.TemporaryDirectory(prefix="avatcado-scala-") as workdir:
        work = Path(workdir)
        install = work / "repository"
        shutil.copytree(repo, install)
        for relative, data in verify_core.verified_files(core_repository()).items():
            file = install / relative
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_bytes(data)
        sample = work / "examples"
        shutil.copytree(ROOT / "examples", sample, ignore=shutil.ignore_patterns("target", "project/project", ".bsp", ".metals"))
        env = {k: os.environ[k] for k in ("PATH", "HOME", "JAVA_HOME", "TMPDIR", "LANG") if k in os.environ}
        if os.environ.get("COURSIER_MODE") == "offline":
            env["COURSIER_MODE"] = "offline"
        env["AVATCADO_CANDIDATE_REPOSITORY"] = str(install)
        subprocess.run([str(ROOT / "scripts/sbt"), "checkout/run", "effects/run",
                        "++3.8.4", "checkout/run", "effects/run"], cwd=sample, env=env, check=True)


def bundle(repo, output):
    """Keep only the four verified Maven files with a stable order, date and POSIX mode."""
    relative = Path("com/avatcado") / MODULE / VERSION
    expected = {relative / (PREFIX + suffix) for suffix in (".jar", ".pom", "-sources.jar", "-javadoc.jar")}
    contents = list(repo.rglob("*"))
    if any(path.is_symlink() for path in contents) or {p.relative_to(repo) for p in contents if p.is_file()} != expected:
        raise RuntimeError("Unexpected files in the Scala candidate repository")
    output.mkdir(parents=True, exist_ok=True)
    artifact = output / f"avatcado-scala-{VERSION}.zip"
    with zipfile.ZipFile(artifact, "x") as archive:
        for path in sorted(expected):
            entry = zipfile.ZipInfo(path.as_posix())
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, (repo / path).read_bytes())
    return artifact


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=Path, help="Write a verified Maven archive to this directory")
    args = parser.parse_args()
    repository = assemble()
    verify_consumers(repository)
    verify_core.verify_gateway(ROOT / "target/gateway")
    if args.out:
        artifact = bundle(repository, args.out)
        print(artifact.name, hashlib.sha256(artifact.read_bytes()).hexdigest())
