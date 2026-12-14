"""Offline unit tests for Andare's local plan executor, deterministic targeting, and CLI commands."""

from __future__ import annotations

import io
import json
import tempfile
import unittest
import urllib.error
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

from andare.__main__ import main
from andare.edit import resolve_target_window, strip_line_number_prefixes
from andare.executor import execute_plan, rollback_run
from andare.ollama import ChatResult, OllamaClient
from andare.plan import generate_local_plan, load_plan, validate_plan
from andare.verify import extract_top_errors


class FakeClient:
    def __init__(self, responders):
        self.responders = responders
        self.calls = []

    def chat(self, model, messages, *, format_schema=None, max_tokens=512, temperature=0.1):
        idx = len(self.calls)
        self.calls.append((model, messages, format_schema))
        content = self.responders(idx, model, messages, format_schema)
        return ChatResult(content=content, prompt_tokens=40, output_tokens=15, tok_per_sec=35.0)


class _FakeHttpResp:
    def __init__(self, body: dict):
        self._raw = json.dumps(body).encode("utf-8")

    def read(self) -> bytes:
        return self._raw

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


class PlanExecutorTests(unittest.TestCase):
    def test_ollama_think_false_and_http_400_fallback(self) -> None:
        client = OllamaClient(num_ctx=8192, think=False)
        seen_payloads: list[dict] = []

        def fake_urlopen(req, timeout=300):
            payload = json.loads(req.data.decode("utf-8"))
            seen_payloads.append(payload)
            if len(seen_payloads) == 1:
                raise urllib.error.HTTPError(
                    req.full_url,
                    400,
                    "Bad Request",
                    {},
                    io.BytesIO(b'{"error":"think parameter is not supported for this model"}'),
                )
            return _FakeHttpResp(
                {
                    "message": {"content": "ok"},
                    "prompt_eval_count": 12,
                    "eval_count": 3,
                    "eval_duration": 100_000_000,
                }
            )

        with mock.patch("urllib.request.urlopen", side_effect=fake_urlopen):
            res1 = client.chat("legacy-model", [{"role": "user", "content": "hi"}])
            res2 = client.chat("legacy-model", [{"role": "user", "content": "hi again"}])

        self.assertEqual(res1.content, "ok")
        self.assertEqual(res2.content, "ok")
        self.assertEqual(len(seen_payloads), 3)
        self.assertFalse(seen_payloads[0]["think"])
        self.assertEqual(seen_payloads[0]["options"]["num_ctx"], 8192)
        self.assertNotIn("think", seen_payloads[1])
        # Cached in _no_think_models for subsequent calls
        self.assertNotIn("think", seen_payloads[2])

    def test_strip_line_number_prefixes_safe_on_real_code(self) -> None:
        echoed = " 968:     case \"/delight\" -> {\n 969:         out.println(\"hi\");\n 970:     }"
        cleaned = strip_line_number_prefixes(echoed, 965, 975)
        self.assertEqual(
            cleaned,
            '    case "/delight" -> {\n        out.println("hi");\n    }',
        )

        # Valid code / YAML / dict keys must NOT be stripped
        yaml_or_dict = "1: first\n1: duplicate_not_monotonic\nname: value"
        self.assertEqual(strip_line_number_prefixes(yaml_or_dict, 50, 60), yaml_or_dict)

        single_label = "8080: http"
        self.assertEqual(strip_line_number_prefixes(single_label, 10, 20), single_label)

    def test_resolve_target_window_deterministic_zero_llm_calls(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / "app.py"
            lines = [f"# header {i}" for i in range(1, 140)]
            lines[129] = "def target_func(x):"
            lines[130] = "    # FIND_ME_ANCHOR"
            lines[131] = "    return x + 1"
            src.write_text("\n".join(lines) + "\n", encoding="utf-8")

            client = FakeClient(lambda *_: self.fail("LLM should not be called for deterministic targeting"))

            w_sym = resolve_target_window(root, rel_path="app.py", symbol="target_func", client=client)
            self.assertEqual((w_sym.rel_path, w_sym.start_line, w_sym.end_line), ("app.py", 130, 139))

            w_lines = resolve_target_window(root, rel_path="app.py", start_line=125, end_line=135, client=client)
            self.assertEqual((w_lines.start_line, w_lines.end_line), (125, 135))

            w_search = resolve_target_window(root, rel_path="app.py", search_query="FIND_ME_ANCHOR", client=client)
            self.assertLessEqual(w_search.start_line, 131)
            self.assertGreaterEqual(w_search.end_line, 131)

            small = root / "small.py"
            small.write_text("def a():\n    return 1\n", encoding="utf-8")
            w_small = resolve_target_window(root, rel_path="small.py", client=client)
            self.assertEqual((w_small.start_line, w_small.end_line), (1, 2))
            self.assertEqual(len(client.calls), 0)

    def test_load_and_validate_json_and_markdown_plans(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "src").mkdir()
            (root / "src" / "app.py").write_text("def run():\n    pass\n", encoding="utf-8")

            json_plan = load_plan(
                "plan.json",
                raw_text=json.dumps(
                    {
                        "goal": "Update app",
                        "project": str(root),
                        "verifyCmd": "python3 -m py_compile src/app.py",
                        "steps": [
                            {"action": "create", "file": "src/util.py", "task": "Create helper"},
                            {"action": "edit", "file": "src/app.py", "symbol": "run", "task": "Use helper"},
                        ],
                    }
                ),
            )
            self.assertEqual(validate_plan(json_plan), [])
            self.assertEqual(len(json_plan.steps), 2)

            md_text = (
                "# Goal: Add CLI flag\n"
                f"- Project: {root}\n"
                "- Verify: python3 -m py_compile src/app.py\n"
                "- Max-Repairs: 1\n\n"
                "1. [create src/util.py] Create helper module\n"
                "2. [edit src/app.py#run] Call helper in run\n"
                "   - context: src/util.py\n"
                "3. [command] python3 -m py_compile src/util.py\n"
            )
            md_plan = load_plan("plan.md", raw_text=md_text)
            self.assertEqual(validate_plan(md_plan), [])
            self.assertEqual(md_plan.max_repairs, 1)
            self.assertEqual(md_plan.steps[1].symbol, "run")
            self.assertEqual(md_plan.steps[1].context, ["src/util.py"])
            self.assertEqual(md_plan.steps[2].action, "command")

            bad_plan = load_plan(
                "bad.json",
                raw_text=json.dumps(
                    {
                        "goal": "Escape test",
                        "project": str(root),
                        "steps": [{"action": "delete", "file": "../outside.txt"}],
                    }
                ),
            )
            errs = validate_plan(bad_plan)
            self.assertTrue(any("escapes project root" in e for e in errs))

    def test_execute_plan_all_actions_and_repair(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cache_dir = root / ".cache"
            (root / "obsolete.txt").write_text("bye\n", encoding="utf-8")
            (root / "config.py").write_text("VERSION = '0.1'\n", encoding="utf-8")
            (root / "app.py").write_text(
                "from helper import greet\n\ndef main():\n    return greet('world')\n",
                encoding="utf-8",
            )
            (root / "test_app.py").write_text(
                "import unittest\nfrom app import main\nfrom config import VERSION\n\n"
                "class T(unittest.TestCase):\n"
                "    def test_ok(self):\n"
                "        self.assertEqual(VERSION, '0.2')\n"
                "        self.assertEqual(main(), 'HI world!')\n",
                encoding="utf-8",
            )

            def respond(idx, model, messages, schema):
                sys_msg = messages[0]["content"]
                user_msg = messages[1]["content"]
                if "Create the complete contents" in sys_msg:
                    return "```python\ndef greet(name: str) -> str:\n    return f'HI {name}'\n```"
                if "Pick where to apply ONE targeted edit" in sys_msg:
                    raise AssertionError("replace_window should skip pick_anchor for small symbol targets")
                if "Rewrite the snippet to fix every error" in sys_msg:
                    return "```python\ndef main():\n    return greet('world') + '!'\n```"
                # First edit attempt introduces a syntax error -> triggers 1 repair
                if "Placement:" in user_msg:
                    return "```python\ndef main():\n    return greet('world'\n```"
                raise AssertionError(f"Unexpected call {idx}: {sys_msg}")

            plan = load_plan(
                "plan.json",
                raw_text=json.dumps(
                    {
                        "goal": "Wire greet and bump version",
                        "project": str(root),
                        "verifyCmd": "python3 -m unittest discover -s . -v",
                        "steps": [
                            {"id": "s1", "action": "create", "file": "helper.py", "task": "Define greet(name)"},
                            {
                                "id": "s2",
                                "action": "create",
                                "file": "notes.txt",
                                "content": "ready\n",
                            },
                            {
                                "id": "s3",
                                "action": "replace",
                                "file": "config.py",
                                "find": "VERSION = '0.1'",
                                "replace": "VERSION = '0.2'",
                            },
                            {
                                "id": "s4",
                                "action": "edit",
                                "file": "app.py",
                                "symbol": "main",
                                "task": "Append ! to greet result",
                                "context": ["helper.py:greet"],
                            },
                            {"id": "s5", "action": "delete", "file": "obsolete.txt"},
                            {"id": "s6", "action": "command", "command": "python3 -c \"print('checked')\""},
                        ],
                    }
                ),
            )
            report = execute_plan(plan, FakeClient(respond), cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual(report.status, "completed")
            self.assertEqual(report.steps[3].repairs_used, 1)
            self.assertEqual(report.local_tokens["calls"], 3)
            self.assertTrue(report.final_verify["passed"])
            self.assertFalse((root / "obsolete.txt").exists())
            self.assertTrue((root / "notes.txt").is_file())
            self.assertTrue(Path(report.diff_path).is_file())
            self.assertGreater(report.est_remote_tokens_saved["savingsPct"], 50)

    def test_final_verify_cross_file_repair(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cache_dir = root / ".cache"
            (root / "math_ops.py").write_text("def double(x: int) -> int:\n    return x * 2\n", encoding="utf-8")
            (root / "caller.py").write_text("from math_ops import double\n\ndef compute() -> int:\n    return double(3)\n", encoding="utf-8")
            (root / "test_math.py").write_text(
                "import unittest\nfrom caller import compute\n\n"
                "class T(unittest.TestCase):\n"
                "    def test_compute(self):\n"
                "        self.assertEqual(compute(), 12)\n",
                encoding="utf-8",
            )

            def respond(idx, model, messages, schema):
                sys_msg = messages[0]["content"]
                user_msg = messages[1]["content"]
                # Step 1 edit to math_ops passes py_compile (`return x * 3` -> 9 != 12)
                if "Pick where to apply ONE targeted edit" in sys_msg:
                    return json.dumps({"action": "REPLACE_LINES", "startLine": 2, "endLine": 2})
                if "Output ONLY the exact code block" in sys_msg:
                    return "```python\n    return x * 3\n```"
                # Final verify points to test_math.py or caller.py; wait - let's have caller.py edited & fixed
                if "Output ONLY the complete updated file" in sys_msg or "Fix every error below" in sys_msg:
                    return "```python\nfrom math_ops import double\n\ndef compute() -> int:\n    return double(4)\n```"
                return "```python\n    return double(4)\n```"

            # Make test failure traceback explicitly point to caller.py via raise inside caller.py on mismatch
            (root / "caller.py").write_text(
                "from math_ops import double\n\ndef compute() -> int:\n    val = double(3)\n    assert val == 12, 'expected 12'\n    return val\n",
                encoding="utf-8",
            )
            plan = load_plan(
                "p.json",
                raw_text=json.dumps(
                    {
                        "goal": "Make compute return 12 using double(4)",
                        "project": str(root),
                        "verifyCmd": "python3 -c \"import caller; caller.compute()\"",
                        "steps": [
                            {"id": "s1", "action": "edit", "file": "math_ops.py", "task": "Multiply by 3"},
                            {
                                "id": "s2",
                                "action": "replace",
                                "file": "caller.py",
                                "find": "val = double(3)",
                                "replace": "val = double(3)",  # leaves val=9 -> AssertionError in caller.py
                            },
                        ],
                    }
                ),
            )
            report = execute_plan(plan, FakeClient(respond), cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual(report.status, "completed")
            self.assertTrue(report.final_verify["passed"])
            self.assertGreaterEqual(report.final_verify["repairsUsed"], 1)
            self.assertIn("double(4)", (root / "caller.py").read_text(encoding="utf-8"))

    def test_dry_run_restores_workspace(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cache_dir = root / ".cache"
            target = root / "cfg.py"
            orig = "A = 1\n"
            target.write_text(orig, encoding="utf-8")

            plan = load_plan(
                "dry.json",
                raw_text=json.dumps(
                    {
                        "goal": "Dry run test",
                        "project": str(root),
                        "steps": [
                            {"action": "replace", "file": "cfg.py", "find": "A = 1", "replace": "A = 2"},
                            {"action": "create", "file": "new.py", "content": "X = 9\n"},
                            {"action": "command", "command": "echo should_skip"},
                        ],
                    }
                ),
            )
            report = execute_plan(plan, FakeClient(lambda *_: ""), dry_run=True, cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual(report.status, "completed")
            self.assertTrue(report.dry_run)
            self.assertTrue(report.rolled_back)
            self.assertEqual(report.steps[2].status, "skipped")
            self.assertEqual(target.read_text(encoding="utf-8"), orig)
            self.assertFalse((root / "new.py").exists())
            diff_txt = Path(report.diff_path).read_text(encoding="utf-8")
            self.assertIn("+A = 2", diff_txt)
            self.assertIn("+X = 9", diff_txt)

    def test_rollback_on_fail_and_manual_rollback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cache_dir = root / ".cache"
            (root / "a.py").write_text("X = 1\n", encoding="utf-8")
            (root / "b.py").write_text("Y = 1\n", encoding="utf-8")

            plan = load_plan(
                "rb.json",
                raw_text=json.dumps(
                    {
                        "goal": "Rollback on fail",
                        "project": str(root),
                        "rollbackOnFail": True,
                        "steps": [
                            {"action": "replace", "file": "a.py", "find": "X = 1", "replace": "X = 2"},
                            {"action": "create", "file": "created.py", "content": "Z = 3\n"},
                            {"action": "delete", "file": "b.py"},
                            {"action": "command", "command": "python3 -c \"import sys; sys.exit(2)\""},
                        ],
                    }
                ),
            )
            report = execute_plan(plan, FakeClient(lambda *_: ""), cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual(report.status, "partial")
            self.assertTrue(report.rolled_back)
            self.assertEqual((root / "a.py").read_text(encoding="utf-8"), "X = 1\n")
            self.assertEqual((root / "b.py").read_text(encoding="utf-8"), "Y = 1\n")
            self.assertFalse((root / "created.py").exists())

            # Test manual rollback_run on a non-auto-rollback run
            plan2 = load_plan(
                "rb2.json",
                raw_text=json.dumps(
                    {
                        "goal": "Manual rollback",
                        "project": str(root),
                        "steps": [{"action": "replace", "file": "a.py", "find": "X = 1", "replace": "X = 99"}],
                    }
                ),
            )
            r2 = execute_plan(plan2, FakeClient(lambda *_: ""), cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual((root / "a.py").read_text(encoding="utf-8"), "X = 99\n")
            rb_info = rollback_run(root, r2.run_id, cache_base=cache_dir)
            self.assertIn("a.py", rb_info["restoredFiles"])
            self.assertEqual((root / "a.py").read_text(encoding="utf-8"), "X = 1\n")

    def test_resume_skips_completed_steps(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cache_dir = root / ".cache"
            (root / "a.py").write_text("VAL = 1\n", encoding="utf-8")

            p1 = load_plan(
                "res.json",
                raw_text=json.dumps(
                    {
                        "goal": "Two-step resumable plan",
                        "project": str(root),
                        "steps": [
                            {"id": "step-1", "action": "replace", "file": "a.py", "find": "VAL = 1", "replace": "VAL = 2"},
                            {"id": "step-2", "action": "command", "command": "python3 -c \"import sys; sys.exit(1)\""},
                        ],
                    }
                ),
            )
            r1 = execute_plan(p1, FakeClient(lambda *_: ""), cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual(r1.status, "partial")

            # Fix step-2 and resume; step-1 would fail if re-run because VAL=1 is gone
            p2 = load_plan(
                "res2.json",
                raw_text=json.dumps(
                    {
                        "goal": "Two-step resumable plan",
                        "project": str(root),
                        "steps": [
                            {"id": "step-1", "action": "replace", "file": "a.py", "find": "VAL = 1", "replace": "VAL = 2"},
                            {"id": "step-2", "action": "command", "command": "python3 -c \"print('ok')\""},
                        ],
                    }
                ),
            )
            r2 = execute_plan(p2, FakeClient(lambda *_: ""), resume_run_id=r1.run_id, cache_base=cache_dir, log=lambda *_: None)
            self.assertEqual(r2.status, "completed")
            self.assertIn("resumed", r2.steps[0].detail)
            self.assertEqual((root / "a.py").read_text(encoding="utf-8"), "VAL = 2\n")

    def test_generate_local_plan_from_outline(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "mod.py").write_text("def greet():\n    return 'hi'\n", encoding="utf-8")

            client = FakeClient(
                lambda *_: json.dumps(
                    {
                        "steps": [
                            {"action": "edit", "file": "mod.py", "symbol": "greet", "task": "Add name arg"},
                            {"action": "command", "command": "python3 -m py_compile mod.py"},
                        ]
                    }
                )
            )
            plan = generate_local_plan("Parameterize greet", root, client, log=lambda *_: None)
            self.assertEqual(len(plan.steps), 2)
            self.assertEqual(plan.steps[0].file, "mod.py")
            self.assertEqual(plan.steps[0].symbol, "greet")
            self.assertEqual(validate_plan(plan), [])

    def test_cli_subcommands_end_to_end(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "sample.py").write_text("def hello():\n    return 'hello'\n", encoding="utf-8")
            plan_path = root / "plan.json"
            plan_path.write_text(
                json.dumps(
                    {
                        "goal": "CLI exec test",
                        "project": str(root),
                        "steps": [
                            {"action": "replace", "file": "sample.py", "find": "'hello'", "replace": "'world'"}
                        ],
                    }
                ),
                encoding="utf-8",
            )

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["outline", "--project", str(root), "--json"])
            self.assertEqual(rc, 0)
            self.assertIn("sample.py", json.loads(buf.getvalue())["outline"])

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["read", "sample.py", "--symbol", "hello", "--project", str(root), "--json"])
            self.assertEqual(rc, 0)
            self.assertEqual(json.loads(buf.getvalue())["symbol"], "hello")

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["search", "hello", "--project", str(root), "--json"])
            self.assertEqual(rc, 0)
            self.assertEqual(json.loads(buf.getvalue())["returnedMatches"], 2)

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["run", "python3 -c \"print('cli_ok')\"", "--project", str(root), "--json"])
            self.assertEqual(rc, 0)
            self.assertEqual(json.loads(buf.getvalue())["output"], "cli_ok")

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["exec", "--schema"])
            self.assertEqual(rc, 0)
            self.assertIn("Andare Plan Format", buf.getvalue())

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["exec", str(plan_path), "--json"])
            self.assertEqual(rc, 0)
            exec_data = json.loads(buf.getvalue())
            self.assertEqual(exec_data["status"], "completed")

            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = main(["runs", "--project", str(root), "--show", "latest", "--json"])
            self.assertEqual(rc, 0)
            self.assertEqual(json.loads(buf.getvalue())["runId"], exec_data["runId"])

    def test_extract_top_errors_filters_unittest_traceback_noise(self) -> None:
        raw = "\n".join(
            [
                "ERROR: test_router (unittest.loader._FailedTest.test_router)",
                "----------------------------------------------------------------------",
                "ImportError: Failed to import test module: test_router",
                "Traceback (most recent call last):",
                '  File "/opt/homebrew/lib/python3.15/unittest/loader.py", line 433, in _find_test_path',
                '  File "/opt/homebrew/lib/python3.15/unittest/loader.py", line 374, in _get_module_from_name',
                '  File "/tmp/proj/tests/test_router.py", line 2, in <module>',
                '  File "/tmp/proj/src/router.py", line 168, in <module>',
                "IndentationError: expected an indented block after 'if' statement on line 167",
            ]
        )
        errs = extract_top_errors(raw, limit=5)
        self.assertTrue(any("IndentationError" in e for e in errs))
        self.assertTrue(any("src/router.py" in e for e in errs))
        self.assertFalse(any("unittest/loader.py" in e for e in errs))


if __name__ == "__main__":
    unittest.main()
