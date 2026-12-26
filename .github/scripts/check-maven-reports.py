#!/usr/bin/env python3
# SafeAI-Desk/.github/scripts/check-maven-reports.py
"""Блокирующая сверка Surefire XML: нельзя тихо пропустить тесты или результаты."""
import argparse
from pathlib import Path
from xml.etree import ElementTree

BASELINE = {
    ("ru.safeai.gateway.usage.repository.UsagePhysicalExplainPerformanceIntegrationTest",
     "explainActualRepositoryQueriesWithSelectiveTenantAndGlobalRange"),
    ("ru.safeai.gateway.usage.repository.UsageExplainAnalyzePerformanceIntegrationTest",
     "explainAnalyzeCoversGlobalModelOrganizationAndUserShapes"),
    ("ru.safeai.gateway.usage.repository.UsagePerformanceIntegrationTest",
     "concurrentAdmissionControlProtectsDatabasePool"),
    ("ru.safeai.gateway.usage.repository.UsagePerformanceIntegrationTest",
     "rollupBackedReportsFor366DaysStayWithinConfiguredSla"),
}

# The ordinary run deliberately skips both large chat-erasure boundaries.
# They are compulsory in the separate Performance CI, not in the legacy Usage SLA job.
STANDARD_SKIPS = BASELINE | {
    ("ru.safeai.gateway.chat.integration.ChatErasureBatchBoundaryV86IntegrationTest",
     "exactlyTenThousandCompletesWithoutOffByOne"),
    ("ru.safeai.gateway.chat.integration.ChatErasureBatchBoundaryV86IntegrationTest",
     "tenThousandAndOneIsRejectedBeforeIntentAndWithoutAnyRedaction"),
}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("mode", choices=["standard", "performance"])
    parser.add_argument("--reports", type=Path, default=Path("backend/target/surefire-reports"))
    args = parser.parse_args()
    reports_dir: Path = args.reports
    files: list[Path] = sorted(reports_dir.glob("TEST-*.xml"))
    if not files:
        raise SystemExit("ОШИБКА: отсутствуют Surefire XML-отчёты")
    cases: list[tuple[tuple[str, str], ElementTree.Element | None,
                      ElementTree.Element | None, ElementTree.Element | None]] = []
    for report in files:
        try:
            root = ElementTree.parse(report).getroot()
        except ElementTree.ParseError as error:
            raise SystemExit(f"ОШИБКА: повреждён XML {report}: {error}") from error
        for c in root.iter("testcase"):
            classname, name = c.get("classname"), c.get("name")
            if not classname or not name:
                raise SystemExit(f"ОШИБКА: отсутствует идентификатор теста в {report}")
            key = (classname, name)
            cases.append((key, c.find("skipped"), c.find("failure"), c.find("error")))
    if not cases:
        raise SystemExit("ОШИБКА: отчёты не содержат выполненных тестов")
    failed = [key for key, _, failure, error in cases if failure is not None or error is not None]
    skipped = {key for key, skip, _, _ in cases if skip is not None}
    executed = {key for key, skip, _, _ in cases if skip is None}
    if failed:
        raise SystemExit(f"ОШИБКА: есть падения тестов: {failed[:20]}")
    if args.mode == "standard":
        if len(cases) < 2000:
            raise SystemExit(f"ОШИБКА: регрессия количества тестов: {len(cases)} < 2000")
        if skipped != STANDARD_SKIPS:
            raise SystemExit(f"ОШИБКА: набор пропусков отличается от {len(STANDARD_SKIPS)} разрешённых performance-тестов: {sorted(skipped ^ STANDARD_SKIPS)}")
    else:
        if skipped:
            raise SystemExit(f"ОШИБКА: пропуски в performance suite: {sorted(skipped)}")
        if not BASELINE.issubset(executed):
            raise SystemExit(f"ОШИБКА: не запущены обязательные performance-тесты: {sorted(BASELINE - executed)}")
    print(f"ПРОВЕРКА OK: режим={args.mode}, отчётов={len(files)}, тестов={len(cases)}, пропусков={len(skipped)}")


if __name__ == "__main__":
    main()
