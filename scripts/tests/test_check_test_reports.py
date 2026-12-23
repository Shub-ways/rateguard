"""Tests scripts/check-test-reports.py on synthetic Surefire reports.

Each case writes reports into a temporary Maven-like tree, runs the checker as CI does and checks
its exit code and the problems it names. Needs only Python 3 (no packages).

Run it with: python scripts/tests/test_check_test_reports.py -v
"""
import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True  # importing the checker must not leave __pycache__ in scripts/
CHECKER = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "check-test-reports.py")
JAVA = "21.0.13.1"
MODULES = ["rateguard-core", "rateguard-redis"]


def write_report(root, module, name, tests=3, failures=0, errors=0, skipped=0, java=JAVA, properties=True):
    """A report shaped like Surefire's. java=None leaves java.version out (other java.* properties
    stay); properties=False leaves out the whole element, as enablePropertiesElement=false does."""
    folder = os.path.join(root, *module.split("/"), "target", "surefire-reports")
    os.makedirs(folder, exist_ok=True)
    block = ""
    if properties:
        block = ('\n  <properties>\n    <property name="java.specification.version" value="21"/>'
                 '\n    <property name="java.vm.version" value="21.0.13.1+2-LTS"/>')
        if java is not None:
            block += f'\n    <property name="java.version" value="{java}"/>'
        block += "\n  </properties>"
    with open(os.path.join(folder, f"TEST-{name}.xml"), "w", encoding="utf-8") as out:
        out.write(f'<?xml version="1.0" encoding="UTF-8"?>\n<testsuite version="3.0.2" name="{name}" time="1.0"'
                  f' tests="{tests}" errors="{errors}" skipped="{skipped}" failures="{failures}">{block}\n'
                  f'  <testcase name="works" classname="{name}" time="0.1"/>\n</testsuite>\n')


class CheckTestReportsTest(unittest.TestCase):

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = temp.name

    def valid(self):
        write_report(self.root, "rateguard-core", "com.example.CoreTest")
        write_report(self.root, "rateguard-redis", "com.example.RedisTest")

    def check(self, java=21, modules=MODULES, github=None):
        """Runs the checker. Outside GitHub Actions unless github names a step-summary file, so
        that the deliberately failing cases never annotate or summarize the real CI job."""
        env = {k: v for k, v in os.environ.items() if k not in ("GITHUB_ACTIONS", "GITHUB_STEP_SUMMARY")}
        if github:
            env.update(GITHUB_ACTIONS="true", GITHUB_STEP_SUMMARY=github)
        args = [sys.executable, CHECKER, "--label", "Self-test", "--java", str(java), "--root", self.root]
        for module in modules:
            args += ["--module", module]
        return subprocess.run(args, env=env, capture_output=True, text=True, encoding="utf-8")

    def problems(self, result):
        return [line.strip()[len("PROBLEM: "):] for line in result.stdout.splitlines() if line.strip().startswith("PROBLEM: ")]

    def assertFails(self, result, *expected):
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(self.problems(result), list(expected), result.stdout)

    def test_valid_reports_on_the_intended_java_pass(self):
        self.valid()
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual(self.problems(result), [])
        self.assertIn("Tests run: 6, failures: 0, errors: 0, skipped: 0; Java 21.0.13.1 (intended 21)", result.stdout)

    def test_a_failed_test_fails(self):
        self.valid()
        write_report(self.root, "rateguard-core", "com.example.OtherTest", failures=1)
        self.assertFails(self.check(), "every test must run and pass (no failures, errors or skips)")

    def test_a_test_error_fails(self):
        self.valid()
        write_report(self.root, "rateguard-redis", "com.example.OtherTest", errors=1)
        self.assertFails(self.check(), "every test must run and pass (no failures, errors or skips)")

    def test_a_skipped_test_fails(self):
        self.valid()
        write_report(self.root, "rateguard-redis", "com.example.OtherTest", skipped=1)
        self.assertFails(self.check(), "every test must run and pass (no failures, errors or skips)")

    def test_a_report_without_properties_fails(self):
        self.valid()
        write_report(self.root, "rateguard-core", "com.example.OtherTest", properties=False)
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(len(self.problems(result)), 1, result.stdout)
        self.assertIn("TEST-com.example.OtherTest.xml doesn't name the Java version its tests ran on", self.problems(result)[0])

    def test_other_java_properties_do_not_stand_in_for_java_version(self):
        self.valid()
        write_report(self.root, "rateguard-core", "com.example.OtherTest", java=None)
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(len(self.problems(result)), 1, result.stdout)
        self.assertIn("TEST-com.example.OtherTest.xml doesn't name the Java version its tests ran on", self.problems(result)[0])

    def test_a_test_jvm_on_another_java_fails(self):
        self.valid()
        write_report(self.root, "rateguard-redis", "com.example.OtherTest", java="25.0.5.1")
        self.assertFails(self.check(), "com.example.OtherTest ran on Java 25.0.5.1, not Java 21")

    def test_all_reports_on_another_java_fail(self):
        self.valid()
        self.assertFails(self.check(java=25), "com.example.CoreTest ran on Java 21.0.13.1, not Java 25",
                         "com.example.RedisTest ran on Java 21.0.13.1, not Java 25")

    def test_a_required_module_without_reports_fails(self):
        write_report(self.root, "rateguard-core", "com.example.CoreTest")
        self.assertFails(self.check(), "no tests ran in rateguard-redis")

    def test_a_required_module_whose_tests_were_all_skipped_fails(self):
        write_report(self.root, "rateguard-core", "com.example.CoreTest")
        write_report(self.root, "rateguard-redis", "com.example.RedisTest", skipped=3)
        self.assertFails(self.check(), "every test must run and pass (no failures, errors or skips)",
                         "no tests ran in rateguard-redis")

    def test_no_reports_at_all_fail(self):
        self.assertFails(self.check(), "no tests ran", "no tests ran in rateguard-core", "no tests ran in rateguard-redis")

    def test_reports_with_no_tests_fail(self):
        write_report(self.root, "rateguard-core", "com.example.CoreTest", tests=0)
        write_report(self.root, "rateguard-redis", "com.example.RedisTest", tests=0)
        self.assertFails(self.check(), "no tests ran", "no tests ran in rateguard-core", "no tests ran in rateguard-redis")

    def test_a_report_that_is_not_xml_fails(self):
        self.valid()
        folder = os.path.join(self.root, "rateguard-core", "target", "surefire-reports")
        with open(os.path.join(folder, "TEST-com.example.Broken.xml"), "w", encoding="utf-8") as out:
            out.write('<testsuite name="cut off')
        result = self.check()
        self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("ParseError", result.stderr)

    def test_github_actions_gets_an_error_annotation_and_summary(self):
        write_report(self.root, "rateguard-core", "com.example.CoreTest", skipped=1)
        summary = os.path.join(self.root, "summary.md")
        result = self.check(modules=["rateguard-core"], github=summary)
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("::error title=Self-test::", result.stdout)
        with open(summary, encoding="utf-8") as text:
            written = text.read()
        self.assertIn("### Self-test: FAILED", written)
        self.assertIn("| rateguard-core | 21.0.13.1 | 3 | 0 | 0 | 1 |", written)

    def test_github_actions_gets_a_notice_when_everything_passed(self):
        self.valid()
        summary = os.path.join(self.root, "summary.md")
        result = self.check(github=summary)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("::notice title=Self-test::", result.stdout)
        with open(summary, encoding="utf-8") as text:
            self.assertIn("### Self-test: passed", text.read())


class FeatureVersionTest(unittest.TestCase):

    def test_feature_versions(self):
        spec = importlib.util.spec_from_file_location("check_test_reports", CHECKER)
        checker = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(checker)
        for version, feature in [("21.0.13.1", 21), ("25", 25), ("25.0.5.1", 25), ("1.8.0_402", 8),
                                 ("26-ea", 26), ("21+35", 21)]:
            self.assertEqual(checker.feature_version(version), feature, version)


if __name__ == "__main__":
    unittest.main()
