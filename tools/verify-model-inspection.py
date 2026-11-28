#!/usr/bin/env python3
"""Compare the packaged CLI and MCP model queries against Document Workspace."""

import argparse
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[1]
FIXTURE = ROOT / "examples/document-workspace-scenarios"
DELETE = "example.documents.DeleteDocument"
POINTS = "inspection.proof.Points"
SOURCE = "src/main/vernac/inspection/proof/model.vernac"


def verify(launcher, home, workspace):
    for path in ("src/main/vernac", "src/test/vernac"):
        shutil.copytree(FIXTURE / path, workspace / path)
    # A second namespace and module make both scope filters observable.
    path = workspace / SOURCE
    path.parent.mkdir(parents=True)
    path.write_text("namespace inspection.proof; value Points(int amount);", encoding="utf-8")
    manifest = path.parent / "vernac-module.vmodule"
    manifest.write_text("module inspection.proof { export inspection.proof.Points; }", encoding="utf-8")
    environment = dict(os.environ)
    environment.pop("VERNAC_PROJECT_CLASSPATH", None)
    environment["JAVA_TOOL_OPTIONS"] = f'{environment.get("JAVA_TOOL_OPTIONS", "")} "-Duser.home={home}"'.strip()

    def cli(operation, *arguments):
        result = subprocess.run([launcher, "model", operation, *arguments], cwd=workspace,
                                env=environment, text=True, capture_output=True, timeout=30)
        assert result.returncode == 0, (result.stdout, result.stderr)
        return json.loads(result.stdout)

    requests = []

    def rpc(method, params=None):
        identifier = len(requests) + 1
        requests.append(dict(jsonrpc="2.0", id=identifier, method=method, params=params or {}))
        return identifier

    def call(name, **arguments):
        return rpc("tools/call", dict(name=name, arguments=arguments))

    rpc("initialize", {"protocolVersion": "2025-11-25"})
    requests.append(dict(jsonrpc="2.0", method="notifications/initialized"))
    lookup = call("list_symbols", kind="use_case", query="delete", namespace="example", limit=1)
    details = call("describe_symbol", symbol=DELETE)
    links = call("find_relationships", symbol=DELETE)
    resource = rpc("resources/read", {"uri": "vernac://docs/ai/inspect-model.md"})
    call("open_overlay", revision=0)
    call("apply_edits", client="1", revision=0, edits=[dict(
        kind="put", path=SOURCE, text="namespace inspection.proof; value Points(int amount, int bonus);")])
    overlay = call("describe_symbol", client="1", revision=1, symbol=POINTS)
    stale = call("describe_symbol", client="1", revision=0, symbol=POINTS)
    saved = call("describe_symbol", symbol=POINTS)
    call("close_overlay", client="1")

    process = subprocess.run([launcher, "mcp"], cwd=workspace, env=environment, text=True,
                             input="".join(json.dumps(request) + "\n" for request in requests),
                             capture_output=True, timeout=60)
    assert process.returncode == 0, (process.stdout, process.stderr)
    replies = {reply["id"]: reply["result"] for reply in map(json.loads, process.stdout.splitlines())}

    def data(identifier):
        reply = replies[identifier]
        assert not reply["isError"], reply
        return reply["structuredContent"]

    assert cli("list", "--kind", "use_case", "--query", "delete", "--namespace", "example", "--limit", "1") == data(lookup)
    assert data(lookup)["symbols"][0]["id"] == DELETE, data(lookup)
    assert cli("describe", "--symbol", DELETE) == data(details)
    assert data(details)["authorization"]["member"] == "DELETE", data(details)
    all_links = cli("relationships", "--symbol", DELETE)
    assert all_links == data(links)
    edges = {(edge["kind"], edge["from"], edge["to"]) for edge in all_links["relationships"]}
    assert ("requires_permission", DELETE, "example.documents.DocumentPermissions") in edges, edges
    assert ("emits", DELETE, "example.documents.DocumentDeleted") in edges, edges
    assert ("invokes", "example.documents.DocumentWeb", DELETE) in edges, edges
    assert any(kind == "scenario_reference" and source.startswith("scenario:example.documents.") for kind, source, _ in edges), edges
    assert all_links["scenarioCatalog"] == "available", all_links
    scenario = "scenario:example.documents.PermittedDeletion.deletesAndEmits"
    assert ("scenario_reference", scenario, DELETE) in edges, edges
    selected = cli("describe", "--symbol", scenario)["scenarioId"]
    report = FIXTURE / "target/surefire-reports/TEST-org.vernac.generated.VernacScenariosTest.xml"
    classpath = ElementTree.parse(report).find("properties/property[@name='java.class.path']").get("value")
    for directory in ("classes", "test-classes"):
        shutil.copytree(FIXTURE / "target" / directory, workspace / "target" / directory)
    run = subprocess.run([launcher, "test", "--warm", "--scenario", selected], cwd=workspace,
                         env=environment | {"VERNAC_PROJECT_CLASSPATH": classpath}, text=True,
                         capture_output=True, timeout=60)
    assert run.returncode == 0 and json.loads(run.stdout)["outcomes"] == {selected: "PASSED"}, (run.stdout, run.stderr)
    page = cli("list", "--namespace", "example", "--limit", "2")
    next_page = cli("list", "--namespace", "example", "--limit", "2", "--offset", str(page["nextOffset"]))
    assert {s["id"] for s in page["symbols"]}.isdisjoint(s["id"] for s in next_page["symbols"])
    assert [entry["id"] for entry in cli("list", "--module", "inspection.proof")["symbols"]] == [POINTS]
    assert "Vernac 0.7.0" in replies[resource]["contents"][0]["text"]
    assert [field["name"] for field in data(overlay)["fields"]] == ["amount", "bonus"]
    assert replies[stale]["structuredContent"]["code"] == "stale_revision", replies[stale]
    assert [field["name"] for field in data(saved)["fields"]] == ["amount"]
    assert "bonus" not in path.read_text()
    bad_scenarios = workspace / "src/test/vernac/broken.vernac"
    bad_scenarios.write_text("not valid Vernac", encoding="utf-8")
    partial = cli("describe", "--symbol", DELETE)
    assert partial["scenarioCatalog"] == "unavailable" and partial["revision"] != all_links["revision"]
    print("Model inspection CLI/MCP parity, typed references, targeted test, pagination, overlay isolation and partial results passed.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("launcher", type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="vernac-model-inspection-") as temporary:
        root = Path(temporary)
        home = root / "home"
        home.mkdir()
        try:
            verify(args.launcher.resolve(), home, root / "workspace")
        finally:
            for endpoint in home.glob(".vernac-workspaces/*/endpoint"):
                try:
                    os.kill(json.loads(endpoint.read_text())["pid"], signal.SIGTERM)
                except ProcessLookupError:
                    pass


if __name__ == "__main__":
    main()
