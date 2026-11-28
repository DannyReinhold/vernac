#!/usr/bin/env python3
"""Exercise two packaged language server sessions alongside a warm CLI check."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile


class Editor:
    def __init__(self, process):
        self.process = process

    def send(self, method, params=None, identifier=None):
        message = dict(jsonrpc="2.0", method=method, params=params)
        if identifier is not None:
            message["id"] = identifier
        body = json.dumps(message).encode()
        self.process.stdin.write(f"Content-Length: {len(body)}\r\n\r\n".encode() + body)
        self.process.stdin.flush()

    def read(self):
        headers = {}
        while True:
            line = self.process.stdout.readline()
            assert line, f"Editor bridge stopped with {self.process.poll()}"
            if line == b"\r\n":
                return json.loads(self.process.stdout.read(int(headers["content-length"])))
            name, value = line.decode().split(":", 1)
            headers[name.lower()] = value.strip()

    def until(self, accept):
        while True:
            message = self.read()
            if accept(message):
                return message

    def diagnose(self, uri):
        message = self.until(lambda reply: reply.get("method") == "textDocument/publishDiagnostics"
                             and reply["params"]["uri"] == uri)
        return message["params"]["diagnostics"]

    def close(self):
        self.send("shutdown", identifier=2)
        self.until(lambda reply: reply.get("id") == 2)
        self.send("exit")
        assert self.process.wait(timeout=10) == 0


def verify(launcher, server):
    with tempfile.TemporaryDirectory(prefix="vernac-editor-") as scratch:
        home = Path(scratch) / "home"
        home.mkdir()
        workspace = Path(scratch) / "workspace with spaces"
        file = workspace / "src/main/vernac/app/model.vernac"
        file.parent.mkdir(parents=True)
        valid = "namespace app; value Counter(int);"
        file.write_text(valid, encoding="utf-8")
        env = dict(os.environ)
        env.pop("VERNAC_PROJECT_CLASSPATH", None)
        env["JAVA_TOOL_OPTIONS"] = f'{env.get("JAVA_TOOL_OPTIONS", "")} "-Duser.home={home}"'.strip()
        with ExitStack() as stack:
            def stop_worker():
                for endpoint in home.glob(".vernac-workspaces/*/endpoint"):
                    try:
                        os.kill(json.loads(endpoint.read_text())["pid"], signal.SIGTERM)
                    except ProcessLookupError:
                        pass

            stack.callback(stop_worker)

            def check_saved():
                result = subprocess.run([launcher, "check", "--warm", workspace, "domain"], env=env,
                                        capture_output=True, text=True, timeout=15)
                assert result.returncode == 0 and json.loads(result.stdout)["valid"], result.stderr
                endpoint, = home.glob(".vernac-workspaces/*/endpoint")
                return json.loads(endpoint.read_text())["pid"]

            def connect(source):
                process = subprocess.Popen([launcher, "editor", workspace, server, "domain"],
                                           stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env)
                stack.callback(lambda: (process.kill(), process.wait()) if process.poll() is None else None)
                client = Editor(process)
                client.send("initialize", {"capabilities": {}, "workspaceFolders": [
                    {"uri": workspace.as_uri(), "name": "proof"}]}, 1)
                assert "capabilities" in client.until(lambda reply: reply.get("id") == 1)["result"]
                client.send("initialized", {})
                client.send("textDocument/didOpen", {"textDocument": {
                    "uri": file.as_uri(), "languageId": "vernac", "version": 1, "text": source}})
                return client

            pid = check_saved()
            first = connect(valid.replace("int", "Missing"))
            assert any("Missing" in diagnostic["message"] for diagnostic in first.diagnose(file.as_uri()))
            second = connect(valid)
            assert not second.diagnose(file.as_uri())
            first.close()
            second.send("textDocument/didChange", {"textDocument": {"uri": file.as_uri(), "version": 2},
                        "contentChanges": [{"text": valid.replace("int", "OtherMissing")}]})
            assert any("OtherMissing" in diagnostic["message"] for diagnostic in second.diagnose(file.as_uri()))
            assert check_saved() == pid
            assert file.read_text(encoding="utf-8") == valid
            second.close()
    print("Two independent editor overlays and the saved CLI check shared one daemon.")


if __name__ == "__main__":
    argument_parser = argparse.ArgumentParser(description=__doc__)
    argument_parser.add_argument("launcher", type=Path)
    argument_parser.add_argument("language_server", type=Path)
    arguments = argument_parser.parse_args()
    verify(arguments.launcher.resolve(), arguments.language_server.resolve())
