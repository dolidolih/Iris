#!/usr/bin/env python3
"""JaCoCo XML(ex/ 전용 보고서)을 파일별 표로 요약한다. CI 가 작업 요약에 붙인다.

사용: scripts/ex-coverage-summary.py app/build/reports/ex-coverage/ex-coverage.xml
"""
import sys
import xml.etree.ElementTree as ET


def counter(node, kind):
    for c in node.findall("counter"):
        if c.get("type") == kind:
            missed, covered = int(c.get("missed")), int(c.get("covered"))
            return covered, missed + covered
    return 0, 0


def cell(covered, total):
    return f"{100 * covered / total:.1f}% ({covered}/{total})" if total else "-"


def main(path):
    root = ET.parse(path).getroot()
    print("### Test coverage — ex/ (party/qwer/iris/ex/**, JVM unit tests)")
    print()
    print("upstream 코드는 이 수치에 들어 있지 않습니다 (codecov.yml 설명 참고).")
    print()
    print("| 파일 | 줄 | 분기 | 테스트되지 않은 줄 |")
    print("|---|---|---|---|")
    for package in root.findall("package"):
        for source in sorted(package.findall("sourcefile"), key=lambda s: s.get("name")):
            missed = [line.get("nr") for line in source.findall("line") if line.get("ci") == "0"]
            print(
                f"| `{source.get('name')}` | {cell(*counter(source, 'LINE'))} "
                f"| {cell(*counter(source, 'BRANCH'))} | {', '.join(missed) or '-'} |"
            )
    print(f"| **합계** | **{cell(*counter(root, 'LINE'))}** | **{cell(*counter(root, 'BRANCH'))}** | |")


if __name__ == "__main__":
    main(sys.argv[1])
