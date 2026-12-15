#!/usr/bin/env python3
"""按知识库接口模板汇总本地回环。只接收成功的 Maven 测试日志，不输出原始 URL、业务内容或标识。"""

import argparse
import csv
import math
import re
from collections import defaultdict
from pathlib import Path

ROUTES = Path(__file__).resolve().parents[1] / "volunteerplatform-knowlegebase" / "生成" / "接口"
TIMING = re.compile(r"DEBUG \[([a-f0-9]+)\].*?API_TIME (\w+) (\S+) status=200 us=(\d+)")
RESULT = re.compile(r"^API_(RESULT|XLSX) ([a-f0-9]+) http=200(?: code=(-?\d+))? ms=(\d+)$")
SCENARIO = re.compile(r"^LATENCY (\w+) ([^ ?]+)(\?[^ ]+)? first=(\d+) p50=(\d+) p95=(\d+) "
                      r"max=(\d+) >=50ms=(\d+)/(\d+)$")
LIMIT_MS = 50


def inventory():
    routes = {}
    for file in sorted(ROUTES.glob("*.md")):
        for line in file.read_text(encoding="utf-8").splitlines():
            match = re.match(r"^\| (GET|POST|PUT|PATCH|DELETE) \| `(/(?:[vae]/|share/)[^`]+)` \|", line)
            if match:
                key = match.groups()
                if key in routes:
                    raise ValueError(f"重复路由 {key}")
                # 说明列可能带 Markdown 转义的竖线，如上传文件的允许类型。
                columns = re.split(r"(?<!\\)\|", line)
                description = columns[4].strip().replace(r"\|", "|")
                if description.startswith(("=", "+", "-", "@")):
                    description = "'" + description
                routes[key] = (file.stem, description)
    if not routes:
        raise ValueError("未找到生成的接口清单")
    return routes


def samples(files, scenarios=None):
    # 服务器日志和客户端输出可能乱序。每个日志内按 traceId 一一对应，拒绝重复计数。
    measured = defaultdict(list)
    for file in dict.fromkeys(f.resolve() for f in files):
        server, client = {}, {}
        passed = False
        with file.open(encoding="utf-8") as stream:
            for line in stream:
                if "[INFO] BUILD SUCCESS" in line:
                    passed = True
                if "[INFO] BUILD FAILURE" in line:
                    raise ValueError(f"{file.name} 含测试失败")
                if scenarios is not None and line.startswith("LATENCY "):
                    match = SCENARIO.fullmatch(line.strip())
                    if not match:
                        raise ValueError(f"{file.name} 场景统计格式不匹配")
                    method, path, query, *times = match.groups()
                    # 只有固定的翻页大小和标签能原样展示，不记录检索词或其他查询参数。
                    labels = [part for part in (query or "").lstrip("?").split("&")
                              if re.fullmatch(r"size=\d+|tab=(?:hot|latest|following|official)", part)]
                    if "keyword=" in (query or ""):
                        labels.append("关键词检索")
                    scenarios.append((method, path, " ".join(labels), *map(int, times)))
                if match := TIMING.search(line):
                    trace, method, path, us = match.groups()
                    if trace in server:
                        raise ValueError(f"{file.name} 存在重复的请求标识")
                    server[trace] = ((method, path), int(us) / 1000)
                if match := RESULT.fullmatch(line.strip()):
                    kind, trace, code, ms = match.groups()
                    if trace in client:
                        raise ValueError(f"{file.name} 存在重复的响应标识")
                    if (kind, code) in {("RESULT", "200"), ("XLSX", None)}:
                        client[trace] = (kind, int(ms))
        if not passed or not server or not client:
            raise ValueError(f"{file.name} 缺少构建成功标志、TraceFilter DEBUG 日志或客户端计时")
        for trace, (key, ms) in server.items():
            if trace in client:
                kind, elapsed = client[trace]
                if (kind == "XLSX") == key[1].endswith(("/export", "/import-template")):
                    measured[key].append((ms, elapsed))
    return measured


def summarize(values):
    ordered = sorted(values)
    if not ordered:
        return [""] * 4
    return [ordered[math.ceil(len(ordered) * p) - 1] for p in (0.5, 0.95, 1)] + [
        sum(ms >= LIMIT_MS for ms in ordered)]


def report(files, output, scenario_output=None):
    routes = inventory()
    scenarios = [] if scenario_output else None
    data = samples(files, scenarios)
    if scenario_output:
        if output.resolve() == scenario_output.resolve():
            raise ValueError("逐路由和逐场景结果需使用不同的文件")
        if not scenarios or any(row[:2] not in routes for row in scenarios):
            raise ValueError("缺少场景统计或存在无法匹配的路由")
        with scenario_output.open("w", encoding="utf-8-sig", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(["方法", "路由模板", "接口说明", "参数摘要（不含编号）", "首次 ms",
                             "预热后 P50 ms", "预热后 P95 ms", "预热后最大 ms", "预热后 ≥50ms 次数", "预热后样本数"])
            for row in scenarios:
                writer.writerow([*row[:2], routes[row[:2]][1], *row[2:]])
    missing = slow = 0
    with output.open("w", encoding="utf-8-sig", newline="") as stream:
        writer = csv.writer(stream)
        writer.writerow(["模块", "方法", "路由模板", "接口说明", "成功样本数", "服务端 P50 ms", "服务端 P95 ms",
                         "服务端最大 ms", "服务端 ≥50ms 次数", "回环 P50 ms", "回环 P95 ms", "回环最大 ms",
                         "回环 ≥50ms 次数", "结果（含首次与预热，回环取整）"])
        for key, (module, description) in sorted(routes.items(), key=lambda item: (item[0][1], item[0][0])):
            values = data[key]
            server = summarize(s for s, _ in values)
            client = summarize(c for _, c in values)
            if not values:
                outcome = "无成功样本"
                missing += 1
            elif key[1] == "/v/home":
                outcome = "接口占位，未加载首页数据"
            elif server[-1] or client[-1]:
                outcome = "有样本达到或超过 50 ms"
                slow += 1
            else:
                outcome = "本轮样本均低于 50 ms"
            writer.writerow([module, *key, description, len(values), *server, *client, outcome])
    print(f"{len(routes)} 条路由，缺成功样本 {missing} 条，出现 ≥50 ms 样本 {slow} 条（不含首页占位）")
    return int(missing > 0)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--scenarios", type=Path, help="同时导出 pageLatency 的首次和预热后统计")
    args = parser.parse_args()
    raise SystemExit(report(args.logs, args.output, args.scenarios))
