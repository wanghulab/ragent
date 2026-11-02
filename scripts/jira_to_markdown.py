"""
Jira JSON → 知识库 Markdown 转换脚本

功能：
  读取 data/jira_ycgys_issues.json，按产品模块（customfield_10123）分组，
  将每个 Issue 转换为结构化的 Markdown，输出到 data/jira-kb/ 目录。

用法：
  python scripts/jira_to_markdown.py

参数（可修改脚本顶部常量）：
  INPUT_FILE  - 输入的 Jira JSON 文件路径
  OUTPUT_DIR  - 输出的 Markdown 目录路径
  MAX_PER_FILE - 单个 .md 文件最多包含多少条 Issue（超过则自动拆分为多个文件）
"""

import json
import os
import re
from collections import defaultdict
from datetime import datetime

# ============================================================
# 配置
# ============================================================
INPUT_FILE = r"F:\Project Repository\ragent\data\jira_ycgys_issues.json"
OUTPUT_DIR = r"F:\Project Repository\ragent\data\jira-kb"
MAX_PER_FILE = 500  # 单个文件最多包含的 Issue 数，超过则拆分为 part-1, part-2 ...


def safe_str(value, default=""):
    """安全获取字符串值"""
    if value is None:
        return default
    return str(value).strip()


def safe_get(obj, *keys, default=""):
    """安全获取嵌套字典值"""
    for key in keys:
        if obj is None:
            return default
        if isinstance(obj, dict):
            obj = obj.get(key)
        else:
            return default
    return safe_str(obj, default)


def clean_text(text):
    """清理文本：去除多余空白、统一换行"""
    if not text:
        return ""
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"\n{3,}", "\n\n", text)
    text = re.sub(r"-{10,}", "---", text)
    return text.strip()


def format_datetime(date_str):
    """格式化日期时间为可读格式"""
    if not date_str:
        return ""
    try:
        dt = datetime.fromisoformat(date_str.replace("+0800", "+08:00"))
        return dt.strftime("%Y-%m-%d %H:%M")
    except (ValueError, TypeError):
        return date_str


def parse_description(description):
    """
    解析 Jira description 字段，拆分为「问题描述」和「处理意见」两部分。
    格式：问题描述:xxx  ---分隔线---  支持人员转研发意见：xxx
    """
    if not description:
        return "", ""

    text = clean_text(description)

    parts = re.split(r"\n?-{5,}\n?", text, maxsplit=1)

    problem = parts[0].strip()
    suggestion = ""

    if len(parts) > 1:
        suggestion = parts[1].strip()
        suggestion = re.sub(r"^支持人员转研发意见[：:]?\s*", "", suggestion)

    problem = re.sub(r"^问题描述[：:]?\s*", "", problem)

    return problem, suggestion


def get_category(issue):
    """获取 Issue 的模块分类（一级 + 二级）"""
    cf = issue.get("fields", {}).get("customfield_10123")
    if cf is None:
        return ("未分类", "未分类")

    primary = safe_str(cf.get("value"), "未分类")
    child = cf.get("child")
    if child and isinstance(child, dict):
        secondary = safe_str(child.get("value"), "其他")
    else:
        secondary = "其他"

    return (primary, secondary)


def issue_to_markdown(issue):
    """将单条 Jira Issue 转换为 Markdown 片段"""
    fields = issue.get("fields", {})
    key = safe_str(issue.get("key"), "UNKNOWN")
    summary = safe_str(fields.get("summary"), "无标题")
    issue_type = safe_get(fields, "issuetype", "name", default="未知")
    issue_category = safe_get(fields, "customfield_10402", "value", default="未知")
    priority = safe_get(fields, "priority", "name", default="未知")
    status = safe_get(fields, "status", "name", default="未知")
    resolution = safe_get(fields, "resolution", "name", default="未解决")
    assignee = safe_get(fields, "assignee", "displayName", default="未分配")
    reporter = safe_get(fields, "reporter", "displayName", default="未知")
    created = format_datetime(safe_str(fields.get("created")))
    resolved = format_datetime(safe_str(fields.get("resolutiondate")))
    updated = format_datetime(safe_str(fields.get("updated")))

    description = safe_str(fields.get("description"))
    problem, suggestion = parse_description(description)

    lines = []
    lines.append(f"## {key} - {summary}")
    lines.append("")
    lines.append("| 属性 | 值 |")
    lines.append("|------|-----|")
    lines.append(f"| Issue 编号 | {key} |")
    lines.append(f"| 类型 | {issue_type} |")
    lines.append(f"| 问题分类 | {issue_category} |")
    lines.append(f"| 优先级 | {priority} |")
    lines.append(f"| 状态 | {status} |")
    lines.append(f"| 解决结果 | {resolution} |")
    lines.append(f"| 处理人 | {assignee} |")
    lines.append(f"| 报告人 | {reporter} |")
    lines.append(f"| 创建时间 | {created} |")
    if resolved:
        lines.append(f"| 解决时间 | {resolved} |")
    lines.append(f"| 更新时间 | {updated} |")
    lines.append("")

    if problem:
        lines.append("### 问题描述")
        lines.append("")
        lines.append(problem)
        lines.append("")

    if suggestion:
        lines.append("### 处理意见")
        lines.append("")
        lines.append(suggestion)
        lines.append("")

    lines.append("---")
    lines.append("")

    return "\n".join(lines)


def write_markdown_files(grouped_issues, output_dir):
    """将分组后的 Issue 写入 Markdown 文件"""
    os.makedirs(output_dir, exist_ok=True)

    stats = []

    for (primary, secondary), issues in sorted(grouped_issues.items()):
        issues_sorted = sorted(issues, key=lambda x: x.get("key", ""), reverse=True)

        total = len(issues_sorted)
        file_count = (total + MAX_PER_FILE - 1) // MAX_PER_FILE

        for part in range(file_count):
            start = part * MAX_PER_FILE
            end = min(start + MAX_PER_FILE, total)
            batch = issues_sorted[start:end]

            if file_count > 1:
                filename = f"{primary} - {secondary} (part-{part + 1}).md"
            else:
                filename = f"{primary} - {secondary}.md"

            safe_dir = os.path.join(output_dir, primary)
            os.makedirs(safe_dir, exist_ok=True)

            filepath = os.path.join(safe_dir, filename)

            with open(filepath, "w", encoding="utf-8") as f:
                f.write(f"# {primary} > {secondary}\n")
                f.write(f"\n")
                f.write(f"> 本文件包含 {len(batch)} 条 Issue，"
                        f"来自 Jira 项目 YCGYS（供应商管理）。\n")
                f.write(f"> 数据范围：{batch[-1].get('key', '?')} ~ {batch[0].get('key', '?')}\n")
                f.write(f"\n")
                f.write(f"---\n")
                f.write(f"\n")

                for issue in batch:
                    f.write(issue_to_markdown(issue))

            print(f"  [OK] {filepath} ({len(batch)} issues)")

            stats.append({
                "primary": primary,
                "secondary": secondary,
                "file": filename,
                "count": len(batch),
            })

    return stats


def print_statistics(grouped_issues, stats):
    """打印统计信息"""
    total_issues = sum(len(v) for v in grouped_issues.values())
    total_files = len(stats)

    print("\n" + "=" * 60)
    print("  转换统计")
    print("=" * 60)
    print(f"  总 Issue 数: {total_issues}")
    print(f"  一级模块数: {len(set(k[0] for k in grouped_issues.keys()))}")
    print(f"  二级模块数: {len(grouped_issues)}")
    print(f"  生成文件数: {total_files}")
    print()

    print("  按模块分布：")
    print(f"  {'一级模块':<16} {'二级模块':<20} {'Issue 数':>8}  {'文件数':>6}")
    print(f"  {'-'*16} {'-'*20} {'-'*8}  {'-'*6}")

    module_stats = defaultdict(lambda: {"total": 0, "files": 0})
    for s in stats:
        key = (s["primary"], s["secondary"])
        module_stats[key]["total"] += s["count"]
        module_stats[key]["files"] += 1

    for (primary, secondary), info in sorted(module_stats.items()):
        print(f"  {primary:<16} {secondary:<20} {info['total']:>8}  {info['files']:>6}")

    print()
    print(f"  输出目录: {OUTPUT_DIR}")
    print("=" * 60)


def main():
    print(f"读取 JSON 文件: {INPUT_FILE}")
    with open(INPUT_FILE, "r", encoding="utf-8") as f:
        issues = json.load(f)

    if not isinstance(issues, list):
        print("错误：JSON 文件顶层不是数组，请检查文件格式。")
        return

    print(f"共加载 {len(issues)} 条 Issue\n")

    print("按模块分组中...")
    grouped = defaultdict(list)
    for issue in issues:
        category = get_category(issue)
        grouped[category].append(issue)

    print(f"共 {len(grouped)} 个模块分组\n")

    print("生成 Markdown 文件...")
    stats = write_markdown_files(grouped, OUTPUT_DIR)

    print_statistics(grouped, stats)


if __name__ == "__main__":
    main()