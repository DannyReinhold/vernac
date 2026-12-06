#!/usr/bin/env python3
"""Replay the versioned freeze fixture with a packaged CLI."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = ROOT / "docs/contracts/1.0.0"
VERSION = "1.0.0"
SOURCE = "src/main/vernac/example/documents/document.vernac"
TEST = "src/test/vernac/example/documents/rules.vernac"


def documented_example():
    page = (ROOT / "docs/ai/native-behavior.md").read_text(encoding="utf-8")
    blocks = page.split("```vernac\n")[1:]
    return [block.split("```", 1)[0] for block in blocks[:2]]


def normalize(value, project):
    if isinstance(value, dict):
        return {key: normalize(item, project) for key, item in value.items()}
    if isinstance(value, list):
        return [normalize(item, project) for item in value]
    if isinstance(value, str):
        return value.replace(str(project), "$WORKSPACE").replace("\\", "/") if str(project) in value else value
    return value


def replay(launcher, project):
    model, tests = documented_example()
    for path, contents in {SOURCE: model, TEST: tests}.items():
        target = project / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(contents, encoding="utf-8")

    messages = []
    steps = {}

    def request(label, method, params):
        identifier = len(messages) + 1
        messages.append(dict(jsonrpc="2.0", id=identifier, method=method, params=params))
        steps[label] = identifier

    def tool(label, name, **arguments):
        request(label, "tools/call", dict(name=name, arguments=arguments))

    request("initialize", "initialize", dict(protocolVersion="2025-11-25", capabilities={},
                                            clientInfo=dict(name="freeze-replay", version=VERSION)))
    messages.append(dict(jsonrpc="2.0", method="notifications/initialized"))
    request("tools", "tools/list", {})
    tool("saved", "check_saved", revision=0)
    tool("overlay", "open_overlay", revision=0)
    invalid = model.replace("self documentTitle = title.", "self missingTitle = title.")
    tool("reject", "apply_checked", client="1", revision=0, edits=[dict(kind="put", path=SOURCE, text=invalid)])
    unmarked = model.replace("self documentTitle = title.", "self.documentTitle(title);")
    tool("rejectUnmarkedJava", "apply_checked", client="1", revision=0,
         edits=[dict(kind="put", path=SOURCE, text=unmarked)])
    fixed = model.replace("require self documentTitle string != \"\"", "require (self documentTitle string length) > 0")
    tool("repair", "apply_checked", client="1", revision=0, edits=[dict(kind="put", path=SOURCE, text=fixed)])
    tool("test", "test_scenario", client="1", revision=1, scenario="example.documents.DocumentRules.rejectsBlankRename")
    tool("close", "close_overlay", client="1")
    environment = dict(os.environ)
    environment.pop("VERNAC_PROJECT_CLASSPATH", None)
    environment["JAVA_TOOL_OPTIONS"] = f'{environment.get("JAVA_TOOL_OPTIONS", "")} "-Duser.home={project / "home"}"'.strip()
    run = subprocess.run([launcher, "mcp"], cwd=project, input="".join(json.dumps(item) + "\n" for item in messages),
                         env=environment, capture_output=True, text=True, timeout=90)
    assert run.returncode == 0, (run.stdout, run.stderr)
    results = {reply["id"]: reply["result"] for reply in map(json.loads, run.stdout.splitlines())}

    def payload(label):
        result = results[steps[label]]
        assert not result["isError"], result
        return normalize(result["structuredContent"], project)

    server = results[steps["initialize"]]
    assert server["serverInfo"]["version"] == VERSION, server
    assert payload("saved")["valid"] is True
    assert payload("reject")["applied"] is False and payload("reject")["revision"] == 0
    unmarked_result = payload("rejectUnmarkedJava")
    assert not unmarked_result["applied"] and unmarked_result["revision"] == 0
    assert any(item["code"] == "vernac.syntax" and item["location"]["line"] > 0
               for item in unmarked_result["diagnostics"]), unmarked_result
    assert payload("repair")["applied"] is True and payload("repair")["revision"] == 1
    assert payload("test")["outcomes"] == {"example.documents.DocumentRules.rejectsBlankRename": "PASSED"}
    assert (project / SOURCE).read_text(encoding="utf-8") == model
    grammar = ROOT / "vernac-compiler/src/main/antlr4/org/vernac/compiler/parser/Vernac.g4"
    api = {
        "vernacVersion": VERSION,
        "grammarSha256": hashlib.sha256(grammar.read_text(encoding="utf-8").encode()).hexdigest(),
        "mcpProtocol": server["protocolVersion"],
        "tools": sorted([{key: value for key, value in item.items() if key != "description"}
                         for item in results[steps["tools"]]["tools"]], key=lambda tool_spec: tool_spec["name"])
    }
    # Keep useful replay output and drop process-specific execution statistics.
    trace = {
        "vernacVersion": VERSION,
        "source": "docs/ai/native-behavior.md#change-a-native-behavior-and-scenario",
        "requests": [item for item in messages if item["method"] != "tools/list"],
        "observations": {key: payload(key) for key in ["saved", "overlay", "reject", "rejectUnmarkedJava", "repair"]},
        "outcomes": payload("test")["outcomes"]
    }
    return {"tool-contract.json": api, "daemon-replay.json": trace}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("launcher", type=Path)
    parser.add_argument("--record", action="store_true", help="Update the reviewed snapshots deliberately")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="vernac-freeze-") as directory:
        for name, result in replay(args.launcher.resolve(), Path(directory)).items():
            file = CONTRACT / name
            expected = json.dumps(result, indent=2, sort_keys=True, ensure_ascii=False) + "\n"
            if args.record:
                file.write_text(expected, encoding="utf-8")
            else:
                assert json.loads(file.read_text(encoding="utf-8")) == result, f"Freeze contract changed: {file}"
    print(f"{VERSION} grammar fingerprint, MCP tool schemas and daemon replay passed.")


if __name__ == "__main__":
    main()
