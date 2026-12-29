import json
import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_evals  # noqa: E402

TASKS_FILE = Path(__file__).resolve().parent / "tasks.json"


class TasksTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tasks = json.loads(TASKS_FILE.read_text(encoding="utf-8"))["tasks"]

    def test_tasks_have_the_expected_shape_and_unique_ids(self):
        self.assertGreaterEqual(len(self.tasks), 10)
        ids = [task["id"] for task in self.tasks]
        self.assertEqual(len(ids), len(set(ids)))
        for task in self.tasks:
            self.assertIsInstance(task["id"], str)
            self.assertTrue(task["id"])
            self.assertIsInstance(task["question"], str)
            self.assertTrue(task["question"].strip())
            self.assertTrue(set(task["needs"]) <= {"workspace", "advisory"})
            self.assertIn("all", task["rules"])
            self.assertIn("none", task["rules"])
            self.assertTrue(task["rules"]["all"])
            for group in ("all", "none"):
                self.assertIsInstance(task["rules"][group], list)
                for pattern in task["rules"][group]:
                    re.compile(pattern)
            self.assertEqual(len(task["examples"]["right"]), 3)
            self.assertEqual(len(task["examples"]["wrong"]), 3)

    def test_examples_are_accepted_and_refused_by_the_rules(self):
        for task in self.tasks:
            for answer in task["examples"]["right"]:
                with self.subTest(task=task["id"], kind="right", answer=answer):
                    self.assertTrue(
                        run_evals.matches_rules(answer, task["rules"]),
                        f"right answer was refused for {task['id']}: {answer}",
                    )
            for answer in task["examples"]["wrong"]:
                with self.subTest(task=task["id"], kind="wrong", answer=answer):
                    self.assertFalse(
                        run_evals.matches_rules(answer, task["rules"]),
                        f"wrong answer was accepted for {task['id']}: {answer}",
                    )

    def test_needs_cover_no_tool_workspace_and_advisory_questions(self):
        needs = [set(task["needs"]) for task in self.tasks]
        self.assertIn(set(), needs)
        self.assertIn({"workspace"}, needs)
        self.assertTrue(any("advisory" in item for item in needs))

    def test_rules_ignore_case_and_newlines_between_patterns(self):
        rules = {"all": ["orders-service", "notifications-service"], "none": ["storefront-service"]}
        self.assertTrue(
            run_evals.matches_rules("ORDERS-SERVICE and\nnotifications-service", rules)
        )
        self.assertFalse(
            run_evals.matches_rules("orders-service, notifications-service and storefront-service", rules)
        )


if __name__ == "__main__":
    unittest.main()
