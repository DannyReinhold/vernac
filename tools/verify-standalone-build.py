#!/usr/bin/env python3
"""Build and run a separate module producer and mixed Java/Vernac consumer."""
import argparse
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile


def write(root, file, content):
    target = root / file
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding="utf-8")


def build(launcher, workspace, expected=0):
    result = subprocess.run([launcher, "build", workspace], capture_output=True, text=True, timeout=60)
    assert result.returncode == expected, (result.stdout, result.stderr)
    report = json.loads(result.stdout)
    assert report["backend"] == "vernac", report
    return report


def verify(launcher):
    with tempfile.TemporaryDirectory(prefix="vernac-standalone-") as directory:
        producer = Path(directory) / "producer with spaces"
        consumer = Path(directory) / "consumer with spaces"
        write(producer, "vernac-build.json", '{"groupId":"example","artifactId":"library","version":"1.0.0"}')
        write(producer, "vernac-module.vmodule", "module example.library { export shared.Title; }")
        write(producer, "src/main/vernac/shared/title.vernac", "namespace shared; value Title(String);")
        published = Path(build(launcher, producer)["artifact"])
        with ZipFile(published) as archive:
            assert "META-INF/vernac/module.json" in archive.namelist()
            assert int.from_bytes(archive.read("shared/domain/Title.class")[6:8], "big") == 69
        dependency = consumer / "local deps/library.jar"
        dependency.parent.mkdir(parents=True)
        shutil.copyfile(published, dependency)

        write(consumer, "vernac-build.json", '{"mainClass":"app.Main","jars":["local deps/library.jar"]}')
        write(consumer, "src/main/vernac/app/model.vernac", """
namespace app;
import shared.Title;
value Summary(Title title);
""")
        write(consumer, "src/main/java/app/Main.java", """
package app;

public class Main {
    public static void main(String[] args) throws Exception {
        var summary = app.domain.Summary.of(shared.domain.Title.of("portable"));
        System.out.println(summary.title().string());
        try (var sql = Main.class.getResourceAsStream("/db/migration/V1__demo.sql")) {
            if (sql == null) throw new IllegalStateException("missing migration");
        }
    }
}
""")
        write(consumer, "src/main/resources/db/migration/V1__demo.sql", "-- reviewed example\n")
        artifact = Path(build(launcher, consumer)["artifact"])
        with ZipFile(artifact) as archive:
            for name in ("app/Main.class", "app/domain/Summary.class"):
                assert int.from_bytes(archive.read(name)[6:8], "big") == 69, name
        published_bytes = artifact.read_bytes()
        completed = subprocess.run(["java", "-jar", artifact], capture_output=True, text=True, timeout=30)
        assert completed.returncode == 0 and completed.stdout.strip() == "portable", completed.stderr
        write(consumer, "src/main/java/app/Main.java", "package app; public class Main { broken }\n")
        assert build(launcher, consumer, 1)["built"] is False
        assert artifact.read_bytes() == published_bytes
        print("Standalone producer, separate consumer, runnable package and failed rebuild verified.")

        transitive = Path(directory) / "transitive"
        write(transitive, "vernac-build.json", json.dumps({
            "mainClass": "app.Main", "dependencies": ["tools.jackson.core:jackson-databind:3.1.7"]}))
        write(transitive, "src/main/vernac/app/title.vernac", "namespace app; value Title(String);")
        write(transitive, "src/main/java/app/Main.java", """
package app;

public class Main {
    public static void main(String[] args) {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        System.out.println(mapper.writeValueAsString(app.domain.Title.of("transitive").string()));
    }
}
""")
        artifact = Path(build(launcher, transitive)["artifact"])
        completed = subprocess.run(["java", "-jar", artifact], capture_output=True, text=True, timeout=30)
        assert completed.returncode == 0 and completed.stdout.strip() == '"transitive"', completed.stderr
        print("Standalone coordinate and transitive runtime dependency verified.")

        persistent = Path(directory) / "billing"
        example = Path(__file__).resolve().parent.parent / "examples/persistent-modules/billing"
        shutil.copytree(example / "src/main", persistent / "src/main")
        shutil.copyfile(example / "vernac-module.vmodule", persistent / "vernac-module.vmodule")
        installed_version = launcher.parent.parent.name.removeprefix("vernac-")
        write(persistent, "vernac-build.json", json.dumps({
            "groupId": "example.modules", "artifactId": "billing", "version": "1.0.0",
            "dependencies": [f"org.vernac:vernac-runtime-jdbc:{installed_version}",
                             "org.springframework:spring-jdbc:7.0.10",
                             "org.springframework:spring-context:7.0.10"]}))
        artifact = Path(build(launcher, persistent)["artifact"])
        with ZipFile(artifact) as archive:
            entries = archive.namelist()
            assert any(name.endswith("/persistence.json") for name in entries)
            assert not any(name.startswith("db/migration/") for name in entries)
        print("Standalone persistent module packaged its reviewed migration history.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("launcher", type=Path)
    verify(parser.parse_args().launcher.resolve())
