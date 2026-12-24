#!/usr/bin/env python3
"""Разбор отчёта Android Lint: сводка по проверкам и понятный код возврата.

Нужен потому, что в :app стоит lint.abortOnError = false: сборка не падает даже
на ошибках уровня Error, и без отдельного разбора отчёт просто лежал бы в
build/reports молча. Этот скрипт печатает то, что стоит смотреть, и выходит с
ненулевым кодом, если найдено хоть что-то — так `make lint` становится
полезной проверкой, а не формальностью.

Заодно напоминает, какие проверки выключены намеренно: если их список в
app/build.gradle.kts вырастет, это должно бросаться в глаза.

    python3 tools/lint_report.py [путь к lint-results-debug.xml] [--all]

--all печатает каждую проблему отдельной строкой, по умолчанию — только Errors
и группировку по id.
"""

from __future__ import annotations

import argparse
import collections
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

# Путь от корня репозитория; на случай переезда считаем его от этого файла.
BUILD_FILE = pathlib.Path(__file__).resolve().parent.parent / "src/app/build.gradle.kts"


def disabled_checks() -> list[str]:
    """Достать id проверок из lint { disable += setOf(...) } без чтения Gradle."""
    if not BUILD_FILE.is_file():
        return []
    text = BUILD_FILE.read_text(errors="replace")
    # Закрытие ищем с новой строки: внутри setOf стоят комментарии, а в них
    # бывают скобки («(docs_ru/…)») — жадный поиск до первой ")" обрезал бы список
    # на середине, и часть выключенных проверок исчезла бы из сводки.
    match = re.search(r"disable \+= setOf\((.*?)\n\s*\)", text, re.DOTALL)
    if not match:
        return []
    return re.findall(r'"([A-Za-z0-9_]+)"', match.group(1))


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "report",
        nargs="?",
        default=str(BUILD_FILE.parent / "app/build/reports/lint-results-debug.xml"),
    )
    parser.add_argument("--all", action="store_true", help="печатать каждую проблему")
    args = parser.parse_args()

    path = pathlib.Path(args.report)
    if not path.is_file():
        print(f"отчёт не найден: {path}\nсначала выполните make lint", file=sys.stderr)
        return 2

    issues = ET.parse(path).getroot().findall("issue")
    grouped = collections.Counter((i.get("severity"), i.get("id")) for i in issues)
    errors = [i for i in issues if i.get("severity") == "Error"]

    print(f"lint: {len(issues)} проблем(ы) в {path.name}")
    for (severity, issue_id), count in sorted(grouped.items()):
        print(f"  {severity:8} {issue_id:28} x{count}")

    if args.all or errors:
        print("--- детали ---")
        shown = issues if args.all else errors
        for issue in shown:
            location = issue.find("location")
            file = (location.get("file") or "?") if location is not None else "?"
            line = (location.get("line") or "") if location is not None else ""
            message = re.sub(r"\s+", " ", issue.get("message") or "")
            print(f"  {issue.get('severity'):8} {issue.get('id'):22} "
                  f"{pathlib.Path(file).name}:{line} {message[:140]}")

    off = disabled_checks()
    if off:
        print(f"выключено намеренно ({len(off)}): {', '.join(off)}")
        print("  обоснование — комментарием рядом с каждой строкой в app/build.gradle.kts")

    if issues:
        print("ИТОГО: есть замечания")
        return 1
    print("ИТОГО: чисто")
    return 0


if __name__ == "__main__":
    sys.exit(main())
