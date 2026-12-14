"""Local text/log summarization helper backed by the scout model."""

from __future__ import annotations

from .ollama import DEFAULT_SCOUT_MODEL, OllamaClient, strip_thinking


def clip_for_summary(text: str, max_chars: int = 12000) -> str:
    """Keep head and tail of oversized logs so error summaries at the end are preserved."""
    if len(text) <= max_chars:
        return text
    head_len = min(4000, max_chars // 3)
    tail_len = max_chars - head_len
    return f"{text[:head_len]}\n... [truncated] ...\n{text[-tail_len:]}"


def summarize_text(
    text: str,
    client: OllamaClient,
    model: str = DEFAULT_SCOUT_MODEL,
    focus: str = "",
) -> str:
    """Compress verbose build logs, test output, or diffs into 3-5 factual bullet points."""
    clipped = clip_for_summary(text.replace("\r\n", "\n"))
    if not clipped.strip():
        return "- (empty input)"

    focus_line = f"\nFocus specifically on: {focus.strip()}" if focus and focus.strip() else ""
    res = client.chat(
        model,
        [
            {
                "role": "system",
                "content": (
                    "Summarize the input into 3-5 concise, factual bullet points (- ...). "
                    "Preserve exact test counts, file names, line numbers, exit status, and compiler error messages. "
                    "Omit boilerplate."
                ),
            },
            {
                "role": "user",
                "content": f"Summarize this output.{focus_line}\n\n{clipped}",
            },
        ],
        max_tokens=180,
        temperature=0.1,
    )
    cleaned = strip_thinking(res.content)
    return cleaned if cleaned else "- (no summary produced)"
