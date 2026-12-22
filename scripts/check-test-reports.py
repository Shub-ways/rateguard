"""Checks the Surefire reports of a Maven build: every test ran, on the intended Java version.

Fails (exit code 1) if there are no reports, if any test failed, had an error or was skipped,
if a report doesn't name the Java version its JVM ran on, if that version isn't the intended one,
or if a required module has no executed tests. Skipped tests are not passed tests: the
Testcontainers suites skip themselves when Docker is missing.

In GitHub Actions it also writes a table to the job summary and a notice (or error) annotation;
annotations can be read without a login, logs can't.

Usage: python scripts/check-test-reports.py --label "Libraries" --java 21 \
           --module rateguard-core --module rateguard-redis
"""
import argparse
import glob
import os
import sys
import xml.etree.ElementTree as ET


def feature_version(version):
    """'21.0.13.1' -> 21, '25' -> 25, '1.8.0_402' -> 8."""
    parts = version.split(".")
    return int(parts[1]) if parts[0] == "1" and len(parts) > 1 else int(parts[0].split("-")[0].split("+")[0])


def module_of(path):
    """The folder that holds target/, relative to the root: 'rateguard-core', 'benchmarks/jmh'."""
    folder = os.path.normpath(path).replace(os.sep, "/").split("/target/surefire-reports/")[0]
    return folder or "."


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--label", required=True)
    parser.add_argument("--java", type=int, required=True, help="intended Java feature version, e.g. 21")
    parser.add_argument("--module", action="append", default=[], help="a module that must have executed tests")
    parser.add_argument("--root", default=".")
    args = parser.parse_args()

    os.chdir(args.root)
    modules = {}
    problems = []
    for path in sorted(glob.glob("**/target/surefire-reports/TEST-*.xml", recursive=True)):
        suite = ET.parse(path).getroot()
        m = modules.setdefault(module_of(path), {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "java": set()})
        for key in ("tests", "failures", "errors", "skipped"):
            m[key] += int(suite.get(key, 0))
        java = next((p.get("value") for p in suite.iter("property") if p.get("name") == "java.version"), None)
        if java is None:
            problems.append(f"{path} doesn't name the Java version its tests ran on")
            continue
        m["java"].add(java)
        if feature_version(java) != args.java:
            problems.append(f"{suite.get('name')} ran on Java {java}, not Java {args.java}")

    total = {key: sum(m[key] for m in modules.values()) for key in ("tests", "failures", "errors", "skipped")}
    if total["tests"] == 0:
        problems.append("no tests ran")
    if total["failures"] or total["errors"] or total["skipped"]:
        problems.append("every test must run and pass (no failures, errors or skips)")
    for required in args.module:
        if modules.get(required, {}).get("tests", 0) - modules.get(required, {}).get("skipped", 0) <= 0:
            problems.append(f"no tests ran in {required}")

    javas = sorted({j for m in modules.values() for j in m["java"]})
    summary = (f"Tests run: {total['tests']}, failures: {total['failures']}, errors: {total['errors']}, "
               f"skipped: {total['skipped']}; Java {', '.join(javas) or '?'} (intended {args.java})")
    print(f"{args.label}: {summary}")
    for name, m in sorted(modules.items()):
        print(f"  {name}: {m['tests']} run, {m['failures']} failed, {m['errors']} errors, {m['skipped']} skipped,"
              f" Java {', '.join(sorted(m['java'])) or '?'}")
    for problem in problems:
        print(f"  PROBLEM: {problem}")

    if os.environ.get("GITHUB_ACTIONS"):
        level = "error" if problems else "notice"
        print(f"::{level} title={args.label}::{summary}" + ("".join(f"%0A{p}" for p in problems)))
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
            out.write(f"### {args.label}: {'FAILED' if problems else 'passed'}\n\n{summary}\n\n")
            out.write("| Module | Java | Run | Failed | Errors | Skipped |\n| --- | --- | ---: | ---: | ---: | ---: |\n")
            for name, m in sorted(modules.items()):
                out.write(f"| {name} | {', '.join(sorted(m['java'])) or '?'} | {m['tests']} | {m['failures']} |"
                          f" {m['errors']} | {m['skipped']} |\n")
            out.write("".join(f"\n- {p}" for p in problems) + "\n\n")

    if problems:
        sys.exit(f"{args.label}: " + "; ".join(problems))


if __name__ == "__main__":
    main()
