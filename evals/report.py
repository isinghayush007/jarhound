"""Turns one or more evaluation results files into one Markdown table.

A results file is a JSONL file written by evals/run_evals.py. With --update-readme the table
replaces the text between the two evals-results marker comments in docs/evaluation.md.
"""

import argparse
import json
import re
import statistics
import sys
from pathlib import Path

EVALS_DIR = Path(__file__).resolve().parent
REPO_ROOT = EVALS_DIR.parent
EVALUATION = REPO_ROOT / "docs" / "evaluation.md"

START_MARKER = "<!-- evals-results:start -->"
END_MARKER = "<!-- evals-results:end -->"


def read_results(path):
    records = []
    for number, line in enumerate(Path(path).read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        try:
            records.append(json.loads(line))
        except json.JSONDecodeError as error:
            raise ValueError(f"{path}:{number}: not valid JSON: {error}")
    return records


def _int(diagnostics, key):
    try:
        return int(diagnostics[key])
    except (KeyError, TypeError, ValueError):
        return None


def _tokens(diagnostics):
    prompt = _int(diagnostics, "input-tokens")
    completion = _int(diagnostics, "output-tokens")
    if prompt is None and completion is None:
        return None
    return (prompt or 0) + (completion or 0)


def _median(values):
    return statistics.median(values) if values else None


def _format(number):
    if number is None:
        return "—"
    if float(number).is_integer():
        return str(int(number))
    return f"{number:.1f}"


def summarize(records, name):
    """Counts runs and solved answers, medians of the diagnostics metrics and rate limits."""
    finals = [record for record in records if record.get("outcome") != "rate_limited"]
    rate_limited = sum(1 for record in records if record.get("outcome") == "rate_limited")
    missing_answer = sum(1 for record in finals if record.get("missing_answer"))
    runs = len(finals)
    solved = sum(1 for record in finals if record.get("outcome") == "solved")
    diagnostics_list = [record.get("diagnostics") or {} for record in finals]

    models = sorted({record.get("model") for record in records if record.get("model")})
    dates = sorted(
        {
            str(record.get("finished_at", ""))[:10]
            for record in records
            if record.get("finished_at")
        }
    )
    if not dates:
        date = "—"
    elif len(dates) == 1:
        date = dates[0]
    else:
        date = f"{dates[0]} to {dates[-1]}"

    return {
        "name": name,
        "model": ", ".join(models) if models else "—",
        "date": date,
        "runs": runs,
        "solved": solved,
        "solved_percent": (solved / runs * 100) if runs else None,
        "tokens": _median([value for value in (_tokens(d) for d in diagnostics_list) if value is not None]),
        "llm_requests": _median(
            [value for value in (_int(d, "llm-requests") for d in diagnostics_list) if value is not None]
        ),
        "tool_calls": _median(
            [value for value in (_int(d, "tool-calls") for d in diagnostics_list) if value is not None]
        ),
        "time_ms": _median(
            [value for value in (_int(d, "total-latency-ms") for d in diagnostics_list) if value is not None]
        ),
        "missing_answer": missing_answer,
        "rate_limited": rate_limited,
    }


def render_table(summaries):
    """Renders one Markdown table with one row per result summary."""
    header = (
        "| Result | Model | Date (UTC) | Runs | Solved | Median tokens | "
        "Median LLM requests | Median tool calls | Median time (ms) | Missing ANSWER | Rate-limited |"
    )
    rule = (
        "| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"
    )
    lines = [header, rule]
    for summary in summaries:
        solved = summary["solved_percent"]
        solved_text = f"{solved:.1f}%" if solved is not None else "—"
        lines.append(
            "| {} | {} | {} | {} | {} | {} | {} | {} | {} | {} | {} |".format(
                _cell(summary["name"]),
                _cell(summary["model"]),
                _cell(summary["date"]),
                summary["runs"],
                solved_text,
                _format(summary["tokens"]),
                _format(summary["llm_requests"]),
                _format(summary["tool_calls"]),
                _format(summary["time_ms"]),
                summary["missing_answer"],
                summary["rate_limited"],
            )
        )
    return "\n".join(lines)


def _cell(value):
    """Escapes a table cell so a pipe in a name or model does not break the table."""
    return str(value).replace("|", "\\|")


def update_readme(text, table):
    pattern = re.compile(re.escape(START_MARKER) + r".*?" + re.escape(END_MARKER), re.DOTALL)
    if not pattern.search(text):
        raise ValueError(f"README is missing the {START_MARKER} and {END_MARKER} markers")
    replacement = START_MARKER + "\n" + table.strip() + "\n" + END_MARKER
    return pattern.sub(lambda match: replacement, text, count=1)


def resolve_path(value):
    path = Path(value)
    if path.exists():
        return path
    if "/" not in value:
        candidate = EVALS_DIR / "results" / (value if value.endswith(".jsonl") else value + ".jsonl")
        if candidate.exists():
            return candidate
    raise FileNotFoundError(value)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("results", nargs="+", help="results files or names under evals/results")
    parser.add_argument(
        "--update-readme",
        action="store_true",
        help="replace the table between the marker comments in docs/evaluation.md",
    )
    parser.add_argument("--readme", type=Path, default=EVALUATION, help="document to update")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv)
    summaries = []
    for value in args.results:
        try:
            path = resolve_path(value)
        except FileNotFoundError:
            print(f"Error: results file not found: {value}", file=sys.stderr)
            return 1
        records = read_results(path)
        name = next((record.get("name") for record in records if record.get("name")), path.stem)
        summaries.append(summarize(records, name))
    table = render_table(summaries)
    if args.update_readme:
        try:
            text = args.readme.read_text(encoding="utf-8")
            args.readme.write_text(update_readme(text, table), encoding="utf-8")
        except (OSError, ValueError) as error:
            print(f"Error: {error}", file=sys.stderr)
            return 1
        print(f"Updated {args.readme}")
    else:
        print(table)
    return 0


if __name__ == "__main__":
    sys.exit(main())
