import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import report  # noqa: E402

REPORT = Path(__file__).resolve().parent / "report.py"


def record(
    task,
    run,
    outcome,
    model="test-model",
    date="2026-12-29T10:00:00Z",
    diagnostics=None,
    name="baseline",
    missing_answer=False,
):
    return {
        "name": name,
        "task": task,
        "run": run,
        "attempt": 1,
        "outcome": outcome,
        "solved": outcome == "solved",
        "answer": "",
        "missing_answer": missing_answer,
        "model": model,
        "exit_code": 0,
        "timed_out": False,
        "finished_at": date,
        "duration_ms": 1000,
        "diagnostics": diagnostics,
        "error": None,
    }


def diagnostics(tokens_in, tokens_out, llm, tools, latency):
    return {
        "model": "test-model",
        "llm-requests": str(llm),
        "input-tokens": str(tokens_in),
        "output-tokens": str(tokens_out),
        "tool-calls": str(tools),
        "total-latency-ms": str(latency),
        "status": "Success",
    }


class ReportTest(unittest.TestCase):
    def test_summary_for_one_result_keeps_rate_limits_apart_and_counts_errors(self):
        records = [
            record("t1", 1, "solved", diagnostics=diagnostics(100, 20, 2, 3, 1000)),
            record("t1", 2, "solved", diagnostics=diagnostics(200, 40, 4, 1, 3000)),
            record("t1", 3, "unsolved", diagnostics=diagnostics(50, 10, 1, 0, 500)),
            record("t1", 4, "error", diagnostics=None, missing_answer=True),
            record("t1", 5, "rate_limited", diagnostics=diagnostics(999, 999, 9, 9, 9999)),
        ]
        summary = report.summarize(records, "baseline")
        self.assertEqual(summary["runs"], 4)
        self.assertEqual(summary["solved"], 2)
        self.assertAlmostEqual(summary["solved_percent"], 50.0)
        self.assertEqual(summary["tokens"], 120)
        self.assertEqual(summary["llm_requests"], 2)
        self.assertEqual(summary["tool_calls"], 1)
        self.assertEqual(summary["time_ms"], 1000)
        self.assertEqual(summary["missing_answer"], 1)
        self.assertEqual(summary["rate_limited"], 1)
        self.assertEqual(summary["model"], "test-model")
        self.assertEqual(summary["date"], "2026-12-29")

        table = report.render_table([summary])
        lines = table.splitlines()
        self.assertEqual(len(lines), 3)
        self.assertIn("Model", lines[0])
        self.assertIn("Solved", lines[0])
        self.assertIn("Missing ANSWER", lines[0])
        self.assertIn("Rate-limited", lines[0])
        self.assertIn("baseline", lines[2])
        self.assertIn("test-model", lines[2])
        self.assertIn("2026-12-29", lines[2])
        self.assertEqual(
            lines[2],
            "| baseline | test-model | 2026-12-29 | 4 | 50.0% | 120 | 2 | 1 | 1000 | 1 | 1 |",
        )

    def test_table_with_two_results_has_one_row_per_result(self):
        first = [
            record("t1", 1, "solved", diagnostics=diagnostics(100, 0, 1, 0, 100)),
        ]
        second = [
            record(
                "t1",
                1,
                "unsolved",
                model="other-model",
                date="2026-12-30T09:00:00Z",
                diagnostics=diagnostics(10, 5, 1, 2, 200),
            ),
            record(
                "t1",
                2,
                "solved",
                model="other-model",
                date="2026-12-30T09:01:00Z",
                diagnostics=diagnostics(20, 5, 1, 2, 400),
            ),
        ]
        table = report.render_table(
            [report.summarize(first, "baseline"), report.summarize(second, "tools")]
        )
        lines = table.splitlines()
        self.assertEqual(len(lines), 4)
        self.assertEqual(
            lines[2], "| baseline | test-model | 2026-12-29 | 1 | 100.0% | 100 | 1 | 0 | 100 | 0 | 0 |"
        )
        self.assertEqual(
            lines[3], "| tools | other-model | 2026-12-30 | 2 | 50.0% | 20 | 1 | 2 | 300 | 0 | 0 |"
        )

    def test_cli_prints_table_and_updates_readme_between_markers(self):
        with tempfile.TemporaryDirectory() as folder:
            first = Path(folder) / "baseline.jsonl"
            second = Path(folder) / "tools.jsonl"
            first.write_text(
                "\n".join(
                    json.dumps(item)
                    for item in [
                        record("t1", 1, "solved", diagnostics=diagnostics(100, 20, 2, 3, 1000)),
                        record("t1", 2, "solved", diagnostics=diagnostics(200, 40, 4, 1, 3000)),
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            second.write_text(
                json.dumps(
                    record(
                        "t1",
                        1,
                        "solved",
                        model="other",
                        date="2026-12-30T00:00:00Z",
                        diagnostics=diagnostics(10, 5, 1, 1, 100),
                        name="tools",
                    )
                )
                + "\n",
                encoding="utf-8",
            )

            captured = io.StringIO()
            with contextlib.redirect_stdout(captured):
                self.assertEqual(report.main([str(first), str(second)]), 0)
            self.assertIn("| baseline | test-model | 2026-12-29 | 2 | 100.0% | 180 | 3 | 2 | 2000 | 0 | 0 |", captured.getvalue())
            self.assertIn("| tools | other | 2026-12-30 | 1 | 100.0% | 15 | 1 | 1 | 100 | 0 | 0 |", captured.getvalue())

            readme = Path(folder) / "README.md"
            readme.write_text(
                "# Title\n\nBefore.\n\n"
                + report.START_MARKER
                + "\nold table\n"
                + report.END_MARKER
                + "\n\nAfter.\n",
                encoding="utf-8",
            )
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(
                    report.main([str(first), "--update-readme", "--readme", str(readme)]), 0
                )
            text = readme.read_text(encoding="utf-8")
            self.assertIn("# Title\n\nBefore.\n", text)
            self.assertIn("\n\nAfter.\n", text)
            self.assertNotIn("old table", text)
            self.assertIn(report.START_MARKER, text)
            self.assertIn(report.END_MARKER, text)
            self.assertIn("| baseline | test-model | 2026-12-29 | 2 | 100.0% | 180 | 3 | 2 | 2000 | 0 | 0 |", text)

            missing = Path(folder) / "missing-markers.md"
            missing.write_text("# No markers\n", encoding="utf-8")
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(
                    report.main([str(first), "--update-readme", "--readme", str(missing)]), 1
                )

    def test_default_update_target_is_the_evaluation_doc(self):
        text = report.EVALUATION.read_text(encoding="utf-8")
        updated = report.update_readme(text, "| new |")
        self.assertIn(report.START_MARKER + "\n| new |\n" + report.END_MARKER, updated)
        self.assertNotIn("_No results recorded yet._", updated)

    def test_median_with_even_number_of_runs(self):
        records = [
            record("t1", 1, "solved", diagnostics=diagnostics(100, 0, 1, 0, 100)),
            record("t1", 2, "solved", diagnostics=diagnostics(200, 0, 3, 2, 300)),
        ]
        summary = report.summarize(records, "even")
        self.assertEqual(summary["tokens"], 150.0)
        self.assertEqual(summary["llm_requests"], 2.0)
        self.assertEqual(summary["time_ms"], 200.0)
        self.assertIn("150", report.render_table([summary]))

    def test_dates_spanning_more_than_one_day_are_shown_as_a_range(self):
        records = [
            record("t1", 1, "solved", date="2026-12-29T10:00:00Z", diagnostics=diagnostics(1, 1, 1, 1, 1)),
            record("t1", 2, "solved", date="2026-12-30T10:00:00Z", diagnostics=diagnostics(1, 1, 1, 1, 1)),
        ]
        summary = report.summarize(records, "range")
        self.assertEqual(summary["date"], "2026-12-29 to 2026-12-30")

    def test_no_runs_yet_shows_placeholder_percentages(self):
        summary = report.summarize([record("t1", 1, "rate_limited", diagnostics=None)], "empty")
        self.assertEqual(summary["runs"], 0)
        self.assertIsNone(summary["solved_percent"])
        self.assertEqual(summary["rate_limited"], 1)
        self.assertIn("Rate-limited", report.render_table([summary]))
        self.assertIn("| 0 | — |", report.render_table([summary]))


if __name__ == "__main__":
    unittest.main()
