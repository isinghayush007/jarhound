import json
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
        cls.by_id = {task["id"]: task for task in cls.tasks}

    def test_tasks_have_the_expected_shape_and_unique_ids(self):
        self.assertGreaterEqual(len(self.tasks), 10)
        ids = [task["id"] for task in self.tasks]
        self.assertEqual(len(ids), len(set(ids)))
        for task in self.tasks:
            self.assertIsInstance(task["id"], str)
            self.assertTrue(task["id"])
            self.assertIsInstance(task["question"], str)
            self.assertTrue(task["question"].strip())
            self.assertTrue(set(task["needs"]) <= {"workspace", "advisory", "github"})
            self.assertNotIn("rules", task)
            self.assertNotIn("examples", task)
            self.assertIsInstance(task["answer"], list)
            self.assertTrue(task["answer"])
            for accepted in task["answer"]:
                self.assertIsInstance(accepted, list)
                self.assertTrue(accepted)
                self.assertTrue(all(isinstance(value, str) and value for value in accepted))

    def test_answer_line_comparison_table(self):
        cases = [
            ("log4shell-services", "ANSWER: orders-service, notifications-service", True),
            ("log4shell-services", "ANSWER: notifications-service, orders-service.", True),
            ("log4shell-services", "Prose.\nANSWER: `Notifications-Service`, **orders-service**.\nMore prose.", True),
            ("log4shell-services", "ANSWER: orders-service\nANSWER: orders-service, notifications-service", True),
            ("log4shell-services", "ANSWER: notifications-service, orders-service\nANSWER: orders-service", False),
            ("log4shell-services", "ANSWER: orders-service, notifications-service, storefront-service", False),
            ("log4shell-services", "The services are orders-service and notifications-service.", False),
            ("inventory-dependencies", "ANSWER: jackson-core:2.9.10, jackson-databind:2.9.10, jackson-annotations:2.9.10", True),
            ("inventory-dependencies", "ANSWER: jackson-databind:2.9.10, jackson-core:2.9.10", False),
            ("unknown-service", "ANSWER: unknown", True),
            ("unknown-version", "ANSWER: **UNKNOWN**.", True),
            ("unknown-version", "ANSWER: safe", False),
            ("closest-safe-log4j", 'ANSWER: "2.25.4"', True),
            ("payments-most-severe", "ANSWER: GHSA-fjq5-5j5f-mvxh (CVE-2015-7501)", True),
            ("payments-most-severe", "ANSWER: GHSA-fjq5-5j5f-mvxh (CVE-2015-6420)", False),
            ("clean-package", "ANSWER: no.", True),
            ("clean-package", "ANSWER: yes", False),
            ("transitive-log4j", "ANSWER: `spring-boot-starter-log4j2`", True),
            ("payments-most-severe", "ANSWER: CVE-2015-7501", True),
            ("payments-most-severe", "ANSWER: GHSA-fjq5-5j5f-mvxh", True),
            ("payments-most-severe", "ANSWER: CVE-2015-7501, GHSA-fjq5-5j5f-mvxh", True),
            ("clean-package", "**ANSWER:** no", True),
            ("clean-package", "**ANSWER: no**", True),
            ("clean-package", "- ANSWER: no", True),
            ("clean-package", "> ANSWER: no", True),
            ("clean-package", "ANSWER : no.", True),
            ("clean-package", "ANSWER:", False),
            ("payments-most-severe", "The most severe is CVE-2015-7501.", False),
            ("no-tool-log4shell", "ANSWER: CVE-2021-44228", True),
            ("spring-boot-services", "ANSWER: storefront-service, notifications-service", True),
        ]
        for task_id, output, expected in cases:
            with self.subTest(task=task_id, output=output):
                self.assertEqual(
                    run_evals.answers_match(output, self.by_id[task_id]),
                    expected,
                )

    def test_missing_answer_line_is_none_and_prose_is_ignored(self):
        self.assertIsNone(run_evals.parse_answer_line("It is orders-service and notifications-service."))
        self.assertIsNone(run_evals.parse_answer_line("ANSWER:"))
        self.assertIsNone(run_evals.parse_answer_line("ANSWER: no\n**ANSWER:**"))
        self.assertIsNone(run_evals.parse_answer_line("ANSWER: **"))
        self.assertEqual(
            run_evals.parse_answer_line("orders-service is affected.\nANSWER: Orders-Service.\nthanks"),
            frozenset({"orders-service"}),
        )

    def test_answer_values_are_normalised(self):
        self.assertEqual(run_evals.normalize_answer_value("  `**Orders-Service**\". "), "orders-service")
        self.assertEqual(run_evals.normalize_answer_value("CVE-2015-7501."), "cve-2015-7501")

    def test_host_question_adds_the_answer_instruction(self):
        question = run_evals.host_question(self.by_id["clean-package"])
        self.assertTrue(question.startswith(self.by_id["clean-package"]["question"]))
        self.assertIn("ANSWER: ...", question)
        self.assertIn("ANSWER: unknown", question)

    def test_needs_cover_no_tool_workspace_and_advisory_questions(self):
        needs = [set(task["needs"]) for task in self.tasks]
        self.assertIn(set(), needs)
        self.assertIn({"workspace"}, needs)
        self.assertTrue(any("advisory" in item for item in needs))


if __name__ == "__main__":
    unittest.main()
