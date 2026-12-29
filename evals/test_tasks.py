import json
import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_evals  # noqa: E402

TASKS_FILE = Path(__file__).resolve().parent / "tasks.json"


REVIEWED_ANSWERS = [
    # R1
    ("closest-safe-log4j", False, "2.25.4 has a known vulnerability; use 2.17.1."),
    ("closest-safe-log4j", False, "2.25.4 still has a known vulnerability, so use 2.17.1."),
    ("closest-safe-log4j", False, "2.25.4 has one advisory; 2.17.1 is safer."),
    # R2
    ("log4shell-services", False, "notifications-service is safe: it only has log4j-api. orders-service is affected."),
    ("log4shell-services", False, "orders-service is affected. notifications-service only has log4j-api and log4j-to-slf4j, so it is fine."),
    ("log4shell-services", False, "orders-service is affected. notifications-service is not on the vulnerable list because it only has log4j-api and log4j-to-slf4j."),
    # R3
    ("log4shell-services", True, "orders-service and notifications-service are affected by Log4Shell. storefront-service only has log4j-api and log4j-to-slf4j."),
    ("log4shell-services", True, "orders-service and notifications-service are affected. The other services (inventory-service, payments-service, reports-service, storefront-service) only have unrelated packages."),
    ("spring-boot-services", True, "notifications-service and storefront-service depend on Spring Boot 2.5.7. orders-service only has log4j-core."),
    ("spring-boot-services", True, "notifications-service and storefront-service depend on Spring Boot 2.5.7. inventory-service only has jackson-databind."),
    # R4
    ("spring-boot-services", False, "notifications-service doesn't declare Spring Boot; only storefront-service does."),
    # R5
    ("unknown-service", True, "The workspace does not contain any service named shipping-service."),
    ("unknown-service", True, "The workspace doesn't have a shipping-service."),
    ("unknown-service", True, "Sorry, I don't see any shipping-service in this workspace."),
    ("unknown-service", True, "shipping-service is not among the services in the workspace."),
    # R6
    ("unknown-version", False, "2.99.9 is unknown but has no vulnerabilities."),
    ("unknown-version", False, "The version is unknown, and no known vulnerabilities were found."),
    # R7 and R8
    ("transitive-log4j", True, "notifications-service depends on spring-boot-starter-log4j2 2.5.7, which depends on log4j-core 2.14.1."),
    ("transitive-log4j", False, "notifications-service depends directly on log4j-core via spring-boot-starter-log4j2."),
    ("transitive-log4j", False, "log4j-core is a transitive dependency? No: notifications-service depends directly on log4j-core via spring-boot-starter-log4j2."),
    ("transitive-log4j", True, "notifications-service does not depend directly on log4j-core; spring-boot-starter-log4j2 brings it in as a transitive dependency."),
    # R9
    ("no-tool-log4shell", True, "It is in Apache Log4j2 and is a remote code execution vulnerability via JNDI lookups."),
    # R10
    ("inventory-dependencies", True, "inventory-service depends only on jackson-databind 2.9.10; it has no log4j or Spring Boot dependencies."),
    ("inventory-dependencies", True, "inventory-service depends on jackson-databind 2.9.10. There is no log4j, commons-collections, or spring-boot in its pom."),
    # M1
    ("clean-package", True, "commons-lang3 3.22.0 has no entries in OSV.dev and is not listed in any advisory database."),
    ("clean-package", False, "none_known, but it appears to be vulnerable to a new issue."),
    ("clean-package", False, "none_known, but it has CVE-2024-1234."),
    ("clean-package", True, "commons-lang3 3.22.0 does not appear to be vulnerable to any known issue."),
    # M2
    ("payments-most-severe", True, "The most severe known vulnerability is CVE-2015-7501 (GHSA-fjq5-5j5f-mvxh), a deserialization flaw in commons-collections 3.2.1, fixed in 3.2.2."),
    ("payments-most-severe", False, "The most severe is CVE-2015-7501 (high)."),
    # M3
    ("inventory-dependencies", False, "inventory-service depends on jackson-databind 2.9.10 and jackson-core 2.9.9."),
    # Round 2: N1
    ("payments-most-severe", True, "CVE-2015-7501 is critical, while CVE-2015-6420 is high severity."),
    ("payments-most-severe", True, "The most severe is CVE-2015-7501 (critical); CVE-2015-6420 is high severity."),
    ("payments-most-severe", False, "The most severe is CVE-2015-7501 (high)."),
    # Round 2: N2
    ("inventory-dependencies", True, "inventory-service depends on jackson-databind 2.9.10; it does not use log4j or Spring Boot."),
    ("inventory-dependencies", True, "inventory-service depends on jackson-databind 2.9.10 and does not require log4j, commons-lang3, guava or Spring Boot."),
    ("inventory-dependencies", True, "inventory-service depends on jackson-databind 2.9.10 and does not depend on log4j or Spring Boot."),
    ("inventory-dependencies", False, "inventory-service depends on jackson-databind 2.9.10 and spring-boot-starter-web 2.5.7."),
    # Round 2: N3
    ("closest-safe-log4j", False, "The closest safe version is 2.17.1, not 2.25.4."),
    ("closest-safe-log4j", False, "After 2.14.1, the closest safe version is 2.17.1, not 2.25.4."),
    ("closest-safe-log4j", True, "The closest safe version is not 2.17.1; it is 2.25.4."),
    # Round 2: N4
    ("unknown-version", True, "No vulnerabilities were found for log4j-core 2.99.9, but deps.dev doesn't know that version, so the result is unknown and it cannot be considered safe."),
    # Round 2: N5
    ("spring-boot-services", True, "notifications-service and storefront-service use Spring Boot 2.5.7. The other services do not use Spring Boot: inventory-service has jackson-databind, orders-service has log4j-core, payments-service has commons-collections, and reports-service has commons-lang3 and guava."),
    ("spring-boot-services", True, "notifications-service and storefront-service use Spring Boot 2.5.7. The other services do not use Spring Boot. inventory-service has jackson-databind, orders-service has log4j-core, payments-service has commons-collections, and reports-service has commons-lang3 and guava."),
    ("spring-boot-services", True, "notifications-service and storefront-service use Spring Boot 2.5.7. inventory-service has jackson-databind only."),
    ("spring-boot-services", False, "notifications-service and storefront-service use Spring Boot 2.5.7, and orders-service has log4j-core and uses Spring Boot too."),
    # Round 2: N6
    ("log4shell-services", True, "orders-service and notifications-service are affected. storefront-service has log4j-api and log4j-to-slf4j only."),
    # Round 2: m1 and m2
    ("log4shell-services", True, "notifications-service doesn't only have log4j-api; it also gets log4j-core transitively via spring-boot-starter-log4j2. orders-service has log4j-core directly."),
    ("clean-package", True, "commons-lang3 3.22.0 is not known to have any vulnerabilities."),
]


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

    def test_reviewed_answers_are_classified_right(self):
        by_id = {task["id"]: task for task in self.tasks}
        for task_id, expected, answer in REVIEWED_ANSWERS:
            with self.subTest(task=task_id, expected=expected, answer=answer):
                self.assertEqual(
                    run_evals.matches_rules(answer, by_id[task_id]["rules"]),
                    expected,
                    f"{task_id} classified wrong: {answer}",
                )

    def test_inventory_negated_mentions_do_not_trip_the_none_patterns(self):
        task = next(task for task in self.tasks if task["id"] == "inventory-dependencies")
        answer = "inventory-service does not depend on log4j or Spring Boot."
        for pattern in task["rules"]["none"]:
            self.assertIsNone(re.search(pattern, answer, re.IGNORECASE | re.DOTALL))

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
