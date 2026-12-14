import json
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from andare.edit import EditAnchor, apply_edit, extract_fenced_code, generate_code, pick_anchor, repair_code
from andare.index import (
    _discover_files,
    build_or_load_index,
    extract_cues,
    extract_headers,
    extract_method_names,
    format_cue_suffix,
)
from andare.locate import locate_target
from andare.mcp_server import handle_request
from andare.ollama import DEFAULT_CODER_MODEL, DEFAULT_LOCATOR_MODEL, ChatResult, strip_thinking
from andare.outline import build_repo_outline, extract_symbols, read_symbol
from andare.runner import run_filtered_command
from andare.search import search_repo
from andare.summarize import clip_for_summary
from andare.verify import detect_verify_command, extract_top_errors, format_unified_diff, verify_candidate


class FakeClient:
    def __init__(self, responders):
        self.responders = responders
        self.calls = []

    def chat(self, model, messages, *, format_schema=None, max_tokens=512, temperature=0.1):
        idx = len(self.calls)
        self.calls.append((model, messages, format_schema))
        content = self.responders(idx, model, messages, format_schema)
        return ChatResult(content=content, prompt_tokens=10, output_tokens=5, tok_per_sec=20.0)


def _large_chat_cli_source(helper_count: int = 310) -> str:
    head = min(helper_count, 190)
    tail_lines = max(0, helper_count - head)
    helpers = "".join(f"    private void helper{i}() {{ }}\n" for i in range(1, head + 1))
    if tail_lines:
        padding = "".join(f"        // comment line {j}\n" for j in range(1, tail_lines))
        helpers += f"    private void setupSession() {{\n{padding}    }}\n"
    return (
        "package com.acme;\n"
        "public class ChatCli {\n"
        + helpers
        + '    private boolean handleCommand(String command) {\n'
        + '        switch (command) {\n'
        + '            case "/help" -> System.out.println("help");\n'
        + '            case "/clear" -> System.out.println("clear");\n'
        + '            default -> System.out.println("unknown");\n'
        + '        }\n'
        + '        return true;\n'
        + '    }\n'
        + '}\n'
    )


class PipelineTests(unittest.TestCase):
    def test_extract_cues_and_headers(self):
        lines = [
            "    private boolean handleCommand(String command) {",
            "        if (command.isEmpty()) {",
            "        } else if (x > 0) {",
            "        } catch (Exception e) {",
            "                messages.size() > 0) {",
            '        out.println("label: value");',
            "        switch (command) {",
            '            case "/help" -> printHelp();',
            '            case "/x" -> {',
            '            case "/clear", "/cls" -> clear();',
            "        }",
        ]
        has_sw, cmds = extract_cues(lines, 1, len(lines))
        self.assertTrue(has_sw)
        self.assertEqual(cmds, ["/help", "/x", "/clear", "/cls"])
        self.assertEqual(format_cue_suffix(has_sw, cmds), " [switch; commands: /help, /x, /clear, /cls]")

        headers = extract_headers(lines, 1, len(lines))
        self.assertEqual(headers, ["private boolean handleCommand(String command) {"])
        self.assertEqual(extract_method_names(lines, 1, len(lines)), ["handleCommand"])

    def test_index_caches_by_mtime(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "repo"
            cache = Path(tmp) / "cache"
            pkg = root / "src" / "main" / "java" / "com" / "acme"
            pkg.mkdir(parents=True)
            cli_path = pkg / "ChatCli.java"
            cli_path.write_text(_large_chat_cli_source(250), encoding="utf-8")

            def respond(idx, model, messages, schema):
                if idx == 0:
                    return json.dumps({"summary": "ChatCli helpers."})
                if idx == 1:
                    return json.dumps({"summary": "handleCommand switch."})
                return json.dumps({"summary": "Interactive ChatCli with handleCommand."})

            cold_client = FakeClient(respond)
            indexed = build_or_load_index(root, cold_client, "scout", cache_base=cache, log=lambda _: None)
            self.assertEqual(len(indexed), 1)
            self.assertEqual(len(cold_client.calls), 3)
            self.assertIn("[switch; commands: /help, /clear]", indexed[0].file_summary)
            self.assertTrue((cache / "repo" / "repo-index.txt").is_file())

            warm_client = FakeClient(lambda *a: json.dumps({"summary": "never"}))
            warm_logs = []
            warm_indexed = build_or_load_index(root, warm_client, "scout", cache_base=cache, log=warm_logs.append)
            self.assertEqual(len(warm_client.calls), 0)
            self.assertEqual(warm_indexed[0].file_summary, indexed[0].file_summary)
            self.assertTrue(any("CACHE HIT" in m for m in warm_logs))

    def test_locate_enum_zoom_hits_target_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "repo"
            cache = Path(tmp) / "cache"
            pkg = root / "src" / "main" / "java" / "com" / "acme"
            other = root / "src" / "main" / "java" / "com" / "other"
            pkg.mkdir(parents=True)
            other.mkdir(parents=True)
            (pkg / "ChatCli.java").write_text(_large_chat_cli_source(260), encoding="utf-8")
            for i in range(10):
                (other / f"Util{i}.java").write_text(f"public class Util{i} {{ }}\n", encoding="utf-8")

            scout = FakeClient(lambda *a: json.dumps({"summary": "Class file."}))
            indexed = build_or_load_index(root, scout, "scout", cache_base=cache, log=lambda _: None)

            seen_prompts = []

            def loc_respond(idx, model, messages, schema):
                seen_prompts.append(messages[1]["content"])
                if "directory" in schema["properties"]:
                    return json.dumps({"directory": "src/main/java/com/acme"})
                if "targetFile" in schema["properties"]:
                    return json.dumps({"targetFile": "src/main/java/com/acme/ChatCli.java"})
                # Both pick-chunk and zoom-window use chunkRange; pick last option (contains handleCommand)
                ranges = schema["properties"]["chunkRange"]["enum"]
                return json.dumps({"chunkRange": ranges[-1]})

            locator = FakeClient(loc_respond)
            trace = []
            win = locate_target("Add a /delight slash command", indexed, locator, "locator", trace, log=lambda _: None)
            self.assertEqual(win.rel_path, "src/main/java/com/acme/ChatCli.java")
            self.assertGreater(win.start_line, 180)
            self.assertLessEqual(win.end_line - win.start_line + 1, 75)
            # Confirm pick-chunk includes compact bare method names and zoom-window uses Sub-windows
            self.assertIn("handleCommand", seen_prompts[-2])
            self.assertIn("Sub-windows:", seen_prompts[-1])
            self.assertNotIn("helper185()", seen_prompts[-1])

    def test_apply_edit_insert_after_before_and_dedupe(self):
        self.assertEqual(strip_thinking("<think>foo</think>\nhi"), "hi")
        self.assertEqual(strip_thinking("[THINK]hmm\n[/THINK]bar"), "bar")
        self.assertEqual(strip_thinking("abc<think>unclosed"), "abc")

        raw_fence = "<think>ok</think>\n```java\n            case \"/hi\" -> out.println(\"hi\");\n```\n"
        self.assertEqual(extract_fenced_code(raw_fence), '            case "/hi" -> out.println("hi");')

        src = (
            "switch (command) {\n"
            '    case "/help" -> help();\n'
            '    default -> unknown();\n'
            "}\n"
        )
        # Echoed anchor line should be deduplicated automatically on INSERT_AFTER
        echoed_after = 'switch (command) {\n    case "/delight" -> out.println("*(^o^)*");'
        after = apply_edit(src, EditAnchor("INSERT_AFTER", 1, 1), echoed_after)
        self.assertIn('switch (command) {\n    case "/delight" -> out.println("*(^o^)*");\n    case "/help"', after)

        # Anchor indentation and existing lines preserved on INSERT_BEFORE
        before_code = '    case "/bye" -> bye();'
        before = apply_edit(after, EditAnchor("INSERT_BEFORE", 4, 4), before_code)
        self.assertIn('    case "/bye" -> bye();\n    default -> unknown();\n', before)
        self.assertTrue(before.endswith("\n"))

    def test_verify_candidate_restores_original_and_repair_succeeds(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "pyproj"
            root.mkdir()
            target = root / "app.py"
            original = 'def run(cmd):\n    if cmd == "/help":\n        print("help")\n'
            target.write_text(original, encoding="utf-8")

            from andare.locate import TargetWindow

            win = TargetWindow("app.py", target, 1, 3)
            lines = original.splitlines()

            def coder_respond(idx, model, messages, schema):
                if idx == 0:
                    return json.dumps({"action": "INSERT_AFTER", "startLine": 3, "endLine": 3})
                if idx == 1:
                    # Invalid Python syntax on first attempt
                    return '```python\n    elif cmd == "/delight"\n        print("*(^o^)*")\n```'
                # Valid Python on repair attempt
                return '```python\n    elif cmd == "/delight":\n        print("*(^o^)*")\n```'

            client = FakeClient(coder_respond)
            trace = []
            anchor = pick_anchor("Add /delight", win, lines, client, "coder", trace, log=lambda _: None)
            bad_code = generate_code("Add /delight", win, lines, anchor, client, "coder", trace, log=lambda _: None)
            bad_candidate = apply_edit(original, anchor, bad_code)

            cmd = detect_verify_command(root, "app.py")
            self.assertEqual(cmd, ["python3", "-m", "py_compile", "app.py"])
            orig_mtime_ns = target.stat().st_mtime_ns
            ok, errs = verify_candidate(root, target, original, bad_candidate, cmd)
            self.assertFalse(ok)
            self.assertTrue(errs)
            # Atomic restore must leave original untouched (including mtime) after failed verification
            self.assertEqual(target.read_text(encoding="utf-8"), original)
            self.assertEqual(target.stat().st_mtime_ns, orig_mtime_ns)

            fixed_code = repair_code("Add /delight", win, lines, anchor, bad_code, errs, client, "coder", trace, log=lambda _: None)
            good_candidate = apply_edit(original, anchor, fixed_code)
            ok2, errs2 = verify_candidate(root, target, original, good_candidate, cmd)
            self.assertTrue(ok2, errs2)
            self.assertEqual(target.read_text(encoding="utf-8"), original)
            self.assertEqual(target.stat().st_mtime_ns, orig_mtime_ns)
            diff = format_unified_diff("app.py", original, good_candidate)
            self.assertIn('+    elif cmd == "/delight":', diff)

    def test_extract_top_errors_filters_maven_boilerplate(self):
        mvn_out = (
            "[INFO] Scanning for projects...\n"
            "[ERROR] COMPILATION ERROR : \n"
            "[INFO] -------------------------------------------------------------\n"
            "[ERROR] /tmp/ChatCli.java:[970,22] illegal escape character\n"
            "[ERROR] /tmp/ChatCli.java:[971,22] cannot find symbol\n"
            "  symbol:   method printSurprise()\n"
            "  location: class com.ecco.ChatCli\n"
            "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile\n"
            "[ERROR] -> [Help 1]\n"
        )
        errs = extract_top_errors(mvn_out, limit=5)
        self.assertEqual(errs[0], "[ERROR] /tmp/ChatCli.java:[970,22] illegal escape character")
        self.assertFalse(any("COMPILATION ERROR" in e for e in errs))
        self.assertFalse(any("Failed to execute goal" in e for e in errs))
        self.assertFalse(any("-> [Help" in e for e in errs))

    def test_default_coder_uses_locator_single_model(self):
        self.assertEqual(DEFAULT_CODER_MODEL, DEFAULT_LOCATOR_MODEL)

    def test_clip_for_summary_preserves_head_and_tail(self):
        big = ("H" * 5000) + ("M" * 6000) + ("T" * 5000)
        clipped = clip_for_summary(big, max_chars=12000)
        self.assertIn("... [truncated] ...", clipped)
        self.assertTrue(clipped.startswith("H" * 4000))
        self.assertTrue(clipped.endswith("T" * 5000))

    def test_mcp_protocol_initialize_list_and_calls(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "mcp_repo"
            cache = Path(tmp) / "mcp_cache"
            root.mkdir()
            target = root / "app.py"
            original = 'def run(cmd):\n    if cmd == "/help":\n        print("help")\n'
            target.write_text(original, encoding="utf-8")

            def respond(idx, model, messages, schema):
                sys_msg = messages[0]["content"]
                if "Summarize what this code chunk" in sys_msg:
                    return json.dumps({"summary": "CLI command handler."})
                if "Summarize the input into 3-5" in sys_msg:
                    return "<think>ok</think>- Tests run: 10, Failures: 0\n- BUILD SUCCESS"
                if schema and "action" in schema.get("properties", {}):
                    return json.dumps({"action": "INSERT_AFTER", "startLine": 3, "endLine": 3})
                return '```python\n    elif cmd == "/color":\n        print("green")\n```'

            client = FakeClient(respond)
            with mock.patch("andare.index.default_cache_base", return_value=cache):
                init = handle_request(
                    {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
                    client,
                    log=lambda _: None,
                )
                self.assertEqual(init["result"]["serverInfo"]["name"], "andare")
                self.assertIsNone(handle_request({"jsonrpc": "2.0", "method": "notifications/initialized"}, client))

                listed = handle_request({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, client)
                tool_names = [t["name"] for t in listed["result"]["tools"]]
                self.assertEqual(
                    tool_names,
                    [
                        "andare_outline",
                        "andare_read_symbol",
                        "andare_search",
                        "andare_run",
                        "andare_index",
                        "andare_locate",
                        "andare_summarize",
                        "andare_edit",
                    ],
                )

                outline_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 20,
                        "method": "tools/call",
                        "params": {"name": "andare_outline", "arguments": {"project": str(root)}},
                    },
                    client,
                    log=lambda _: None,
                )
                outline_text = outline_resp["result"]["content"][0]["text"]
                self.assertIn("# 1 files,", outline_text)
                self.assertIn("func run [L1-L3]", outline_text)

                sym_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 21,
                        "method": "tools/call",
                        "params": {"name": "andare_read_symbol", "arguments": {"project": str(root), "relPath": "app.py", "symbol": "run"}},
                    },
                    client,
                    log=lambda _: None,
                )
                sym_text = sym_resp["result"]["content"][0]["text"]
                self.assertIn("--- app.py L1-3/3 (run) ---", sym_text)
                self.assertIn("def run(cmd):", sym_text)

                batch_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 210,
                        "method": "tools/call",
                        "params": {
                            "name": "andare_read_symbol",
                            "arguments": {
                                "project": str(root),
                                "reads": [
                                    {"relPath": "app.py", "startLine": 1, "endLine": 2},
                                    {"relPath": "app.py", "startLine": 3, "endLine": 3},
                                ],
                            },
                        },
                    },
                    client,
                    log=lambda _: None,
                )
                batch_text = batch_resp["result"]["content"][0]["text"]
                self.assertIn("--- app.py L1-2/3", batch_text)
                self.assertIn("--- app.py L3-3/3", batch_text)

                search_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 211,
                        "method": "tools/call",
                        "params": {"name": "andare_search", "arguments": {"project": str(root), "query": "/help"}},
                    },
                    client,
                    log=lambda _: None,
                )
                search_text = search_resp["result"]["content"][0]["text"]
                self.assertIn("1 matches in 1 files", search_text)
                self.assertIn("app.py:", search_text)

                run_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 22,
                        "method": "tools/call",
                        "params": {
                            "name": "andare_run",
                            "arguments": {
                                "cwd": str(root),
                                "command": "python3 -c \"[print(f'line {i}') for i in range(60)]; print('ALL 10 TESTS PASSED')\"",
                            },
                        },
                    },
                    client,
                    log=lambda _: None,
                )
                run_text = run_resp["result"]["content"][0]["text"]
                self.assertIn("filtered=61L/", run_text)
                self.assertIn("ALL 10 TESTS PASSED", run_text)
                for line in run_text.splitlines():
                    if "log=" in line:
                        log_path = line.split("log=", 1)[1].strip()
                        if log_path:
                            Path(log_path).unlink(missing_ok=True)

                loc_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 3,
                        "method": "tools/call",
                        "params": {"name": "andare_locate", "arguments": {"project": str(root), "query": "run cmd"}},
                    },
                    client,
                    log=lambda _: None,
                )
                self.assertFalse(loc_resp["result"]["isError"])
                loc_data = json.loads(loc_resp["result"]["content"][0]["text"])
                self.assertEqual(loc_data["relPath"], "app.py")
                self.assertIn("def run(cmd):", loc_data["code"])

                sum_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 4,
                        "method": "tools/call",
                        "params": {"name": "andare_summarize", "arguments": {"text": "Tests run: 10, Failures: 0\nBUILD SUCCESS"}},
                    },
                    client,
                    log=lambda _: None,
                )
                sum_data = json.loads(sum_resp["result"]["content"][0]["text"])
                self.assertIn("Tests run: 10", sum_data["summary"])

                dry_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 5,
                        "method": "tools/call",
                        "params": {"name": "andare_edit", "arguments": {"project": str(root), "task": "Add /color", "apply": False}},
                    },
                    client,
                    log=lambda _: None,
                )
                dry_data = json.loads(dry_resp["result"]["content"][0]["text"])
                self.assertTrue(dry_data["verified"], dry_data)
                self.assertFalse(dry_data["applied"])
                self.assertEqual(target.read_text(encoding="utf-8"), original)

                apply_resp = handle_request(
                    {
                        "jsonrpc": "2.0",
                        "id": 6,
                        "method": "tools/call",
                        "params": {"name": "andare_edit", "arguments": {"project": str(root), "task": "Add /color", "apply": True}},
                    },
                    client,
                    log=lambda _: None,
                )
                apply_data = json.loads(apply_resp["result"]["content"][0]["text"])
                self.assertTrue(apply_data["verified"])
                self.assertTrue(apply_data["applied"])
                self.assertIn('elif cmd == "/color":', target.read_text(encoding="utf-8"))

    def test_swift_cues_headers_and_discovery(self):
        lines = [
            "public struct WeatherService {",
            "    public init(baseURL: URL) {",
            "    }",
            '    public func fetchWeather(for query: String, units: String = "f") async throws -> WeatherReport {',
            "        switch state {",
            "            case .loading:",
            "                return",
            "        }",
            "    }",
            "    private func decode<T: Decodable>(_ data: Data) -> T {",
            "        fatalError()",
            "    }",
            "}",
        ]
        has_sw, cmds = extract_cues(lines, 1, len(lines))
        self.assertTrue(has_sw)
        self.assertEqual(cmds, [])
        self.assertEqual(
            extract_method_names(lines, 1, len(lines)),
            ["init", "fetchWeather", "decode"],
        )
        headers = extract_headers(lines, 1, len(lines))
        self.assertIn("public init(baseURL: URL) {", headers)
        self.assertTrue(any("func fetchWeather" in h for h in headers))
        self.assertTrue(any("func decode<T: Decodable>" in h for h in headers))

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "swift_app"
            (root / "Sources" / "EccoCore").mkdir(parents=True)
            (root / "Sources" / "EccoTests").mkdir(parents=True)
            (root / "Tests").mkdir(parents=True)
            (root / "scripts").mkdir(parents=True)
            (root / "Sources" / "EccoCore" / "WeatherService.swift").write_text("struct WeatherService {}\n", encoding="utf-8")
            (root / "Sources" / "EccoTests" / "main.swift").write_text("print(1)\n", encoding="utf-8")
            (root / "Tests" / "AppTests.swift").write_text("struct AppTests {}\n", encoding="utf-8")
            (root / "scripts" / "build.sh").write_text("#!/usr/bin/env bash\n", encoding="utf-8")

            default_rels = [r for r, _, _ in _discover_files(root, "improve weather card")]
            self.assertEqual(default_rels, ["Sources/EccoCore/WeatherService.swift", "scripts/build.sh"])

            test_rels = [r for r, _, _ in _discover_files(root, "add weather test")]
            self.assertIn("Sources/EccoTests/main.swift", test_rels)
            self.assertIn("Tests/AppTests.swift", test_rels)
            self.assertEqual(test_rels[0], "Sources/EccoCore/WeatherService.swift")

    def test_swift_verify_command_detection_and_error_extraction(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "swift_proj"
            root.mkdir()
            self.assertEqual(detect_verify_command(root, "Foo.swift"), ["swiftc", "-typecheck", "Foo.swift"])

            (root / "Package.swift").write_text("// swift-tools-version: 5.9\n", encoding="utf-8")
            self.assertEqual(detect_verify_command(root, "Sources/Foo.swift"), ["swift", "build"])

            (root / "scripts").mkdir()
            (root / "scripts" / "build.sh").write_text("#!/usr/bin/env bash\n", encoding="utf-8")
            self.assertEqual(detect_verify_command(root, "Sources/Foo.swift"), ["bash", "scripts/build.sh"])

        swiftc_out = (
            "Sources/Foo.swift:10:9: warning: variable 'unused' was never used\n"
            "Sources/Foo.swift:12:5: error: cannot find 'missingHelper' in scope\n"
            "Sources/Foo.swift:15:12: error: expected '}' in struct\n"
        )
        errs = extract_top_errors(swiftc_out, limit=5)
        self.assertEqual(len(errs), 2)
        self.assertTrue(all("error:" in e for e in errs))
        self.assertFalse(any("warning:" in e for e in errs))

    def test_outline_and_read_symbol_swift_java_python(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "poly"
            (root / "Sources").mkdir(parents=True)
            (root / "Sources" / "View.swift").write_text(
                "import SwiftUI\n"
                "@MainActor\n"
                "public struct ChatView {\n"
                "    public func sendMessage(_ text: String) -> Bool {\n"
                '        let msg = "{ok}"\n'
                "        return !msg.isEmpty\n"
                "    }\n"
                "}\n",
                encoding="utf-8",
            )
            (root / "App.py").write_text(
                "def first():\n"
                "    x = 1\n"
                "    return x\n"
                "\n"
                "def second():\n"
                "    return 2\n",
                encoding="utf-8",
            )
            (root / "Main.java").write_text(
                "public class Main {\n"
                "    private void greet() {\n"
                '        System.out.println("hi");\n'
                "    }\n"
                "}\n",
                encoding="utf-8",
            )

            outline = build_repo_outline(root)
            self.assertEqual(outline["fileCount"], 3)
            self.assertIn("struct ChatView [L3-L8]", outline["outline"])
            self.assertIn("func sendMessage [L4-L7]", outline["outline"])
            self.assertIn("func first [L1-L3]", outline["outline"])
            self.assertIn("class Main [L1-L5]", outline["outline"])

            swift_sym = read_symbol(root, "Sources/View.swift", symbol="sendMessage", context_lines=0)
            self.assertEqual((swift_sym["startLine"], swift_sym["endLine"]), (4, 7))
            self.assertIn("sendMessage", swift_sym["code"])
            self.assertNotIn("struct ChatView", swift_sym["code"])

            py_sym = read_symbol(root, "App.py", symbol="first", context_lines=0)
            self.assertEqual((py_sym["startLine"], py_sym["endLine"]), (1, 3))
            self.assertNotIn("def second", py_sym["code"])

            with self.assertRaises(ValueError):
                read_symbol(root, "../outside.txt", symbol="x")
            with self.assertRaises(ValueError):
                read_symbol(root, "Main.java", symbol="doesNotExist")

    def test_runner_filters_verbose_output_and_preserves_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "proj"
            logs = Path(tmp) / "logs"
            root.mkdir()

            short_res = run_filtered_command(root, "echo hello-world", logs_dir=logs)
            self.assertFalse(short_res["filtered"])
            self.assertEqual(short_res["output"], "hello-world")
            self.assertIsNone(short_res["logPath"])

            long_pass = run_filtered_command(
                root,
                "python3 -c \"[print(f'noise {i}') for i in range(60)]; print('Tests run: 12, Failures: 0'); print('BUILD SUCCESS')\"",
                logs_dir=logs,
            )
            self.assertTrue(long_pass["filtered"])
            self.assertEqual(long_pass["exitCode"], 0)
            self.assertTrue(Path(long_pass["logPath"]).is_file())
            self.assertTrue(any("Tests run: 12" in h for h in long_pass["highlights"]))
            self.assertLess(len("\n".join(long_pass["highlights"])), long_pass["rawChars"])

            long_fail = run_filtered_command(
                root,
                "python3 -c \"[print(f'info line {i}') for i in range(55)]; print('Sources/Foo.swift:12:5: error: cannot find symbol'); import sys; sys.exit(1)\"",
                logs_dir=logs,
            )
            self.assertTrue(long_fail["filtered"])
            self.assertEqual(long_fail["exitCode"], 1)
            self.assertTrue(any("error: cannot find symbol" in h for h in long_fail["highlights"]))

    def test_mcp_deterministic_profile_and_search(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "det_repo"
            (root / "Sources").mkdir(parents=True)
            (root / "Tests").mkdir(parents=True)
            (root / "Sources" / "Core.py").write_text(
                "def greet(name):\n    return f'hi {name}'\n\ndef bye():\n    return 'bye'\n",
                encoding="utf-8",
            )
            (root / "Tests" / "TestCore.py").write_text(
                "def test_greet():\n    assert greet('joe') == 'hi joe'\n",
                encoding="utf-8",
            )
            client = FakeClient(lambda *a: "")

            listed = handle_request(
                {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
                client,
                profile="deterministic",
            )
            names = [t["name"] for t in listed["result"]["tools"]]
            self.assertEqual(
                names,
                ["andare_outline", "andare_read_symbol", "andare_search", "andare_run"],
            )

            blocked_edit = handle_request(
                {
                    "jsonrpc": "2.0",
                    "id": 2,
                    "method": "tools/call",
                    "params": {"name": "andare_edit", "arguments": {"project": str(root), "task": "add x"}},
                },
                client,
                profile="deterministic",
            )
            self.assertTrue(blocked_edit["result"]["isError"])
            self.assertIn("--profile full", blocked_edit["result"]["content"][0]["text"])

            # includeTests defaults to True now
            outline_resp = handle_request(
                {
                    "jsonrpc": "2.0",
                    "id": 3,
                    "method": "tools/call",
                    "params": {"name": "andare_outline", "arguments": {"project": str(root)}},
                },
                client,
                profile="deterministic",
            )
            outline_text = outline_resp["result"]["content"][0]["text"]
            self.assertIn("# 2 files,", outline_text)
            self.assertIn("Tests/TestCore.py", outline_text)

            # Search literal, regex, maxMatches, and pathPrefix escape validation
            lit = search_repo(root, "greet", max_matches=1)
            self.assertEqual(lit["returnedMatches"], 1)
            self.assertGreaterEqual(lit["totalMatches"], 2)
            self.assertTrue(lit["truncated"])

            rx = search_repo(root, r"def\s+test_\w+", regex=True)
            self.assertEqual(rx["filesMatched"], 1)
            self.assertIn("Tests/TestCore.py", rx["matchesByFile"])

            with self.assertRaises(ValueError):
                search_repo(root, "greet", path_prefix="../outside")

            # Short command plain-text output is strictly tighter than JSON
            short_plain = handle_request(
                {
                    "jsonrpc": "2.0",
                    "id": 4,
                    "method": "tools/call",
                    "params": {"name": "andare_run", "arguments": {"cwd": str(root), "command": "echo hi"}},
                },
                client,
                profile="deterministic",
            )["result"]["content"][0]["text"]
            short_json = handle_request(
                {
                    "jsonrpc": "2.0",
                    "id": 5,
                    "method": "tools/call",
                    "params": {"name": "andare_run", "arguments": {"cwd": str(root), "command": "echo hi", "format": "json"}},
                },
                client,
                profile="deterministic",
            )["result"]["content"][0]["text"]
            self.assertTrue(short_plain.startswith("exit=0 "))
            self.assertLess(len(short_plain), len(short_json))


if __name__ == "__main__":
    unittest.main()
