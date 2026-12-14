"""Minimal Ollama HTTP client and non-backtracking output helpers."""

from __future__ import annotations

import json
import os
import urllib.error
import urllib.request
from dataclasses import dataclass

DEFAULT_BASE_URL = os.environ.get("OLLAMA_HOST", "http://localhost:11434")
DEFAULT_SCOUT_MODEL = "hf.co/LiquidAI/LFM2.5-1.2B-Instruct-GGUF:Q4_K_M"
DEFAULT_LOCATOR_MODEL = "hf.co/mistralai/Ministral-3-3B-Instruct-2512-GGUF:Q4_K_M"
DEFAULT_CODER_MODEL = DEFAULT_LOCATOR_MODEL


@dataclass(frozen=True)
class ChatResult:
    content: str
    prompt_tokens: int
    output_tokens: int
    tok_per_sec: float


def strip_thinking(text: str) -> str:
    """Iteratively remove <think>...</think> and [THINK]...[/THINK] blocks."""
    if not text:
        return ""
    markers = (
        ("<think>", "</think>"),
        ("[think]", "[/think]"),
    )
    out = text
    for open_tag, close_tag in markers:
        while True:
            lowered = out.lower()
            start = lowered.find(open_tag)
            if start < 0:
                break
            end = lowered.find(close_tag, start + len(open_tag))
            if end < 0:
                out = out[:start]
                break
            out = out[:start] + out[end + len(close_tag) :]
    return out.strip()


def enum_schema(field_name: str, values: list[str]) -> dict:
    """Return a JSON Schema forcing a single required enum string field."""
    return {
        "type": "object",
        "properties": {field_name: {"type": "string", "enum": values}},
        "required": [field_name],
    }


def parse_json_relaxed(text: str) -> dict | None:
    """Parse JSON object from model output, stripping thinking tags if present."""
    cleaned = strip_thinking(text)
    if not cleaned:
        return None
    try:
        parsed = json.loads(cleaned)
        return parsed if isinstance(parsed, dict) else None
    except json.JSONDecodeError:
        pass
    left = cleaned.find("{")
    right = cleaned.rfind("}")
    if left >= 0 and right > left:
        try:
            parsed = json.loads(cleaned[left : right + 1])
            return parsed if isinstance(parsed, dict) else None
        except json.JSONDecodeError:
            return None
    return None


class OllamaClient:
    """Stdlib-only Ollama `/api/tags` and `/api/chat` client."""

    def __init__(
        self,
        base_url: str = DEFAULT_BASE_URL,
        *,
        num_ctx: int = 8192,
        think: bool = False,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.num_ctx = int(num_ctx)
        self.think = bool(think)
        self._no_think_models: set[str] = set()

    def list_models(self) -> list[str]:
        req = urllib.request.Request(f"{self.base_url}/api/tags", method="GET")
        with urllib.request.urlopen(req, timeout=15) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        models = data.get("models", [])
        return [m["name"] for m in models if isinstance(m, dict) and "name" in m]

    def chat(
        self,
        model: str,
        messages: list[dict[str, str]],
        *,
        format_schema: dict | None = None,
        max_tokens: int = 512,
        temperature: float = 0.1,
        num_ctx: int | None = None,
        think: bool | None = None,
    ) -> ChatResult:
        effective_ctx = self.num_ctx if num_ctx is None else int(num_ctx)
        effective_think = self.think if think is None else bool(think)

        def _build_payload(include_think: bool) -> bytes:
            payload: dict = {
                "model": model,
                "messages": messages,
                "stream": False,
                "keep_alive": "15m",
                "options": {
                    "num_ctx": effective_ctx,
                    "temperature": temperature,
                    "num_predict": max_tokens,
                    "repeat_penalty": 1.2 if format_schema is not None else 1.15,
                },
            }
            if format_schema is not None:
                payload["format"] = format_schema
            if include_think:
                payload["think"] = False
            return json.dumps(payload).encode("utf-8")

        send_think_false = (not effective_think) and (model not in self._no_think_models)
        for attempt in range(2):
            body = _build_payload(send_think_false)
            req = urllib.request.Request(
                f"{self.base_url}/api/chat",
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            try:
                with urllib.request.urlopen(req, timeout=300) as resp:
                    data = json.loads(resp.read().decode("utf-8"))
                break
            except urllib.error.HTTPError as exc:
                err_body = exc.read().decode("utf-8", errors="replace")
                exc.close()
                if attempt == 0 and send_think_false and exc.code == 400 and "think" in err_body.lower():
                    self._no_think_models.add(model)
                    send_think_false = False
                    continue
                raise RuntimeError(f"Ollama HTTP {exc.code}: {err_body}") from exc

        msg = data.get("message") or {}
        content = msg.get("content") or ""
        prompt_tokens = int(data.get("prompt_eval_count") or 0)
        output_tokens = int(data.get("eval_count") or 0)
        eval_ns = int(data.get("eval_duration") or 0)
        tok_per_sec = (output_tokens / (eval_ns / 1e9)) if eval_ns > 0 and output_tokens > 0 else 0.0
        return ChatResult(
            content=content,
            prompt_tokens=prompt_tokens,
            output_tokens=output_tokens,
            tok_per_sec=tok_per_sec,
        )
