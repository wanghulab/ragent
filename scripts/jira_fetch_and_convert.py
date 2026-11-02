"""
Jira 数据拉取 + Markdown 转换脚本（含解决方案字段）

功能：
  1. 自动发现 Jira 中的"解决方案"自定义字段
  2. 通过 Jira REST API 分页拉取全部 Issue 数据（含解决方案）
  3. 根据 cookie 进行认证（与 curl 命令一致）
  4. 保存原始 JSON 到 data/ 目录
  5. 将数据按产品模块分组，转换为结构化的 Markdown 文件

用法：
  # 方式 1：从 Jira API 拉取（自动发现解决方案字段）
  python scripts/jira_fetch_and_convert.py --cookie "JSESSIONID=xxx; atlassian.xsrf.token=xxx"

  # 方式 2：手动指定解决方案字段 ID
  python scripts/jira_fetch_and_convert.py --cookie "..." --solution-field "customfield_12345"

  # 方式 3：从已有 JSON 文件直接转换
  python scripts/jira_fetch_and_convert.py --json-file data/jira_ycgys_issues.json

参数说明：
  --cookie          Jira 登录后的 Cookie 字符串
  --base-url        Jira 基础 URL，默认 https://gfjira.yyrd.com
  --jql             自定义 JQL
  --solution-field  解决方案自定义字段 ID（如 customfield_12345），留空则自动发现
  --json-file       从已有 JSON 文件读取
  --json-output     拉取后保存的原始 JSON 文件路径
  --output-dir      Markdown 输出目录
  --max-per-file    单个 .md 文件最多包含的 Issue 数
  --page-size       每次 API 请求的条数（默认 100）
"""

import argparse
import json
import os
import re
import sys
import time
from collections import defaultdict
from datetime import datetime
from html.parser import HTMLParser
from urllib.parse import urljoin

# ============================================================
# 默认配置
# ============================================================
DEFAULT_BASE_URL = "https://gfjira.yyrd.com"
DEFAULT_JQL = (
    "project in (YCGYS, YCWY) "
    "AND issuetype = 支持问题 "
    "AND status = 支持确认完成 "
    "order by created DESC"
)
DEFAULT_SOLUTION_FIELD = "customfield_10411"  # Jira 中「解决方案」字段的 ID
DEFAULT_JSON_OUTPUT = r"F:\Project Repository\ragent\data\jira_full.json"
DEFAULT_OUTPUT_DIR = r"F:\Project Repository\ragent\data\jira-kb"
DEFAULT_MAX_PER_FILE = 500
DEFAULT_PAGE_SIZE = 100


# ============================================================
# 工具函数
# ============================================================

def safe_str(value, default=""):
    if value is None:
        return default
    return str(value).strip()


def safe_get(obj, *keys, default=""):
    for key in keys:
        if obj is None:
            return default
        if isinstance(obj, dict):
            obj = obj.get(key)
        else:
            return default
    return safe_str(obj, default)


def clean_text(text):
    if not text:
        return ""
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"\n{3,}", "\n\n", text)
    text = re.sub(r"-{10,}", "---", text)
    return text.strip()


def format_datetime(date_str):
    if not date_str:
        return ""
    try:
        dt = datetime.fromisoformat(date_str.replace("+0800", "+08:00"))
        return dt.strftime("%Y-%m-%d %H:%M")
    except (ValueError, TypeError):
        return date_str


def parse_description(description):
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


def get_project_key(issue):
    """获取 Issue 所属项目 key（优先从 fields.project.key，兜底从 issue key 提取）"""
    fields = issue.get("fields", {})
    project = fields.get("project", {})
    pk = safe_str(project.get("key"))
    if pk:
        return pk
    key = safe_str(issue.get("key"))
    match = re.match(r"^([A-Za-z]+)-\d+", key)
    if match:
        return match.group(1)
    return "UNKNOWN"


# ============================================================
# HTML 标签清理
# ============================================================

class HTMLStripper(HTMLParser):
    """去除 HTML 标签，保留文本内容"""
    def __init__(self):
        super().__init__()
        self.text = []

    def handle_data(self, data):
        self.text.append(data)

    def get_text(self):
        return "".join(self.text)


def strip_html(html_text):
    if not html_text:
        return ""
    stripper = HTMLStripper()
    try:
        stripper.feed(html_text)
    except Exception:
        return html_text
    return stripper.get_text().strip()


def extract_solution_text(field_value):
    """
    从 Jira 自定义字段值中提取解决方案文本。
    Jira 富文本字段可能返回纯文本、HTML 字符串、或空值。
    """
    if field_value is None:
        return ""

    if isinstance(field_value, str):
        text = clean_text(field_value)
        if re.search(r"<[a-zA-Z]+", text):
            text = strip_html(text)
        return text

    if isinstance(field_value, dict):
        text = safe_str(field_value.get("rendered", ""))
        if not text:
            return ""
        return strip_html(text)

    return ""


# ============================================================
# Issue → Markdown
# ============================================================

def issue_to_markdown(issue, solution_field_id=None):
    fields = issue.get("fields", {})
    key = safe_str(issue.get("key"), "UNKNOWN")
    summary = safe_str(fields.get("summary"), "无标题")
    project_key = get_project_key(issue)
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

    # 提取解决方案
    solution = ""
    if solution_field_id:
        solution = extract_solution_text(fields.get(solution_field_id))

    lines = []
    lines.append(f"## [{project_key}] {key} - {summary}")
    lines.append("")
    lines.append("| 属性 | 值 |")
    lines.append("|------|-----|")
    lines.append(f"| Issue 编号 | {key} |")
    lines.append(f"| 所属项目 | {project_key} |")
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

    if solution:
        lines.append("### 解决方案")
        lines.append("")
        lines.append(solution)
        lines.append("")

    lines.append("---")
    lines.append("")

    return "\n".join(lines)


# ============================================================
# Jira API 辅助
# ============================================================

def _make_headers(cookie):
    return {
        "Cookie": cookie,
        "Accept": "application/json",
        "Content-Type": "application/json",
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
        "X-Atlassian-Token": "no-check",
    }


def _get_json(requests, url, headers, params=None, timeout=60):
    resp = requests.get(url, headers=headers, params=params, timeout=timeout)
    resp.raise_for_status()
    return resp.json()


# ============================================================
# 解决方案字段自动发现
# ============================================================

def discover_solution_field(requests, base_url, cookie):
    """
    查询 Jira 的自定义字段列表，自动匹配"解决方案"字段。
    返回 (field_id, field_name) 或 (None, None)。
    """
    url = urljoin(base_url.rstrip("/") + "/", "rest/api/2/field")
    headers = _make_headers(cookie)

    print("正在查询 Jira 字段列表，自动发现「解决方案」字段...")
    try:
        fields = _get_json(requests, url, headers)
    except Exception as e:
        print(f"  警告：无法获取字段列表 ({e})，将跳过解决方案字段。")
        return None, None

    # 匹配关键字：解决方案、解决方式、处理方案、resolution note
    candidates = []
    for f in fields:
        name = safe_str(f.get("name"))
        fid = safe_str(f.get("id"))
        if not name or not fid:
            continue
        if any(kw in name for kw in ["解决方案", "解决方式", "处理方案", "Resolution", "Solution"]):
            candidates.append((fid, name))

    if not candidates:
        print("  未找到名称含「解决方案」的字段。")
        return None, None

    if len(candidates) == 1:
        fid, fname = candidates[0]
        print(f"  自动发现: {fname} ({fid})")
        return fid, fname

    print("  发现多个候选字段：")
    for i, (fid, fname) in enumerate(candidates, 1):
        print(f"    [{i}] {fname} ({fid})")

    # 优先选名称最匹配的
    for fid, fname in candidates:
        if fname == "解决方案":
            print(f"  自动选择: {fname} ({fid})")
            return fid, fname

    fid, fname = candidates[0]
    print(f"  自动选择第一个: {fname} ({fid})")
    return fid, fname


# ============================================================
# Jira API 拉取
# ============================================================

def fetch_issues_from_jira(base_url, cookie, jql, page_size, json_output, solution_field_id=None, max_pages=None):
    """
    通过 Jira REST API 分页拉取全部 Issue。
    使用标准 /rest/api/2/search 接口，fields=*all 拉取全部字段（含自定义字段）。
    每拉取一页立即增量写入 JSON，中断后数据不丢失。
    max_pages: 限制最大拉取页数，None 表示拉取全部。
    """
    try:
        import requests
    except ImportError:
        print("错误：需要安装 requests 库")
        print("  pip install requests")
        sys.exit(1)

    search_url = urljoin(base_url.rstrip("/") + "/", "rest/api/2/search")
    headers = _make_headers(cookie)

    os.makedirs(os.path.dirname(json_output) or ".", exist_ok=True)

    page = 1
    start_at = 0
    total = None
    all_count = 0

    print(f"\nJira API: {search_url}")
    print(f"JQL: {jql}")
    print(f"每页: {page_size} 条")
    if max_pages:
        print(f"限制: 最多拉取 {max_pages} 页")
    if solution_field_id:
        print(f"解决方案字段: {solution_field_id}")
    print()

    # 初始化 JSON 文件（写入开头 `[`）
    tmp_path = json_output + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        f.write("[\n")

    first_item = True

    while True:
        if max_pages and page > max_pages:
            print(f"  已达到最大页数限制 ({max_pages} 页)，停止拉取。")
            break

        params = {
            "jql": jql,
            "startAt": start_at,
            "maxResults": page_size,
            "fields": "*all",
            "expand": "renderedFields",
        }

        print(f"  拉取第 {page} 页 (startAt={start_at})...", end=" ", flush=True)

        try:
            data = _get_json(requests, search_url, headers, params=params)
        except Exception as e:
            print(f"\n  请求失败: {e}")
            if "401" in str(e) or "403" in str(e):
                print("  提示：Cookie 可能已过期，请重新从浏览器获取。")
            print(f"  已保存 {all_count} 条到 {tmp_path}，可手动改后缀为 .json 后使用。")
            sys.exit(1)

        if total is None:
            total = data.get("total", 0)
            print(f"总计 {total} 条 Issue")
            if total == 0:
                print("  没有匹配的 Issue，请检查 JQL 是否正确。")
                return []

        issues = data.get("issues", [])
        if not issues:
            print("  没有更多数据。")
            break

        # 增量写入当前页
        with open(tmp_path, "a", encoding="utf-8") as f:
            for i, issue in enumerate(issues):
                if not first_item or i > 0:
                    f.write(",\n")
                elif first_item and i == 0:
                    first_item = False
                f.write("  " + json.dumps(issue, ensure_ascii=False, indent=2).replace("\n", "\n  "))

        all_count += len(issues)
        print(f"已获取 {all_count}/{total}")

        if all_count >= total:
            break

        start_at += page_size
        page += 1

        time.sleep(0.3)

    # 关闭 JSON 数组
    with open(tmp_path, "a", encoding="utf-8") as f:
        f.write("\n]\n")

    # 替换为正式文件
    if os.path.exists(json_output):
        os.remove(json_output)
    os.rename(tmp_path, json_output)

    print(f"\n拉取完成：共 {all_count} 条 Issue")

    # 统计解决方案字段覆盖率
    if solution_field_id:
        with open(json_output, "r", encoding="utf-8") as f:
            saved_issues = json.load(f)
        has_solution = sum(
            1 for i in saved_issues
            if i.get("fields", {}).get(solution_field_id) is not None
        )
        print(f"  其中含解决方案: {has_solution}/{all_count}")
    print()

    print(f"已保存到: {json_output}")

    with open(json_output, "r", encoding="utf-8") as f:
        return json.load(f)


# ============================================================
# Markdown 生成
# ============================================================

def write_markdown_files(grouped_issues, output_dir, max_per_file, solution_field_id=None):
    os.makedirs(output_dir, exist_ok=True)

    stats = []

    for (primary, secondary), issues in sorted(grouped_issues.items()):
        issues_sorted = sorted(issues, key=lambda x: x.get("key", ""), reverse=True)

        total = len(issues_sorted)
        file_count = (total + max_per_file - 1) // max_per_file

        for part in range(file_count):
            start = part * max_per_file
            end = min(start + max_per_file, total)
            batch = issues_sorted[start:end]

            if file_count > 1:
                filename = f"{primary} - {secondary} (part-{part + 1}).md"
            else:
                filename = f"{primary} - {secondary}.md"

            safe_dir = os.path.join(output_dir, primary)
            os.makedirs(safe_dir, exist_ok=True)

            filepath = os.path.join(safe_dir, filename)

            project_keys = sorted(set(get_project_key(i) for i in batch))

            with open(filepath, "w", encoding="utf-8") as f:
                f.write(f"# {primary} > {secondary}\n")
                f.write(f"\n")
                f.write(f"> 本文件包含 {len(batch)} 条 Issue，"
                        f"来自 Jira 项目 {', '.join(project_keys)}。\n")
                f.write(f"> 数据范围：{batch[-1].get('key', '?')} ~ {batch[0].get('key', '?')}\n")
                f.write(f"\n")
                f.write(f"---\n")
                f.write(f"\n")

                for issue in batch:
                    f.write(issue_to_markdown(issue, solution_field_id))

            print(f"  [OK] {filepath} ({len(batch)} issues)")

            stats.append({
                "primary": primary,
                "secondary": secondary,
                "file": filename,
                "count": len(batch),
                "projects": project_keys,
            })

    return stats


def print_statistics(grouped_issues, stats, output_dir, solution_field_id=None):
    total_issues = sum(len(v) for v in grouped_issues.values())
    total_files = len(stats)

    print("\n" + "=" * 60)
    print("  转换统计")
    print("=" * 60)
    print(f"  总 Issue 数: {total_issues}")
    print(f"  一级模块数: {len(set(k[0] for k in grouped_issues.keys()))}")
    print(f"  二级模块数: {len(grouped_issues)}")
    print(f"  生成文件数: {total_files}")
    if solution_field_id:
        print(f"  解决方案字段: {solution_field_id}")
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
    print(f"  输出目录: {output_dir}")
    print("=" * 60)


# ============================================================
# 主流程
# ============================================================

def main():
    parser = argparse.ArgumentParser(
        description="Jira 数据拉取 + Markdown 转换（含解决方案字段）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog="""
示例：
  # 从 API 拉取（自动发现解决方案字段）
  python jira_fetch_and_convert.py --cookie "JSESSIONID=xxx; atlassian.xsrf.token=xxx"

  # 手动指定解决方案字段
  python jira_fetch_and_convert.py --cookie "..." --solution-field "customfield_12345"

  # 从已有 JSON 文件转换
  python jira_fetch_and_convert.py --json-file data/jira_ycgys_issues.json
        """,
    )

    parser.add_argument("--cookie", help="Jira Cookie 字符串（从浏览器复制）")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="Jira 基础 URL")
    parser.add_argument("--jql", default=DEFAULT_JQL, help="JQL 查询语句")
    parser.add_argument("--solution-field", default=DEFAULT_SOLUTION_FIELD,
                        help=f"解决方案自定义字段 ID（默认 {DEFAULT_SOLUTION_FIELD}）")
    parser.add_argument("--json-file", help="已有 JSON 文件路径（跳过 API 拉取）")
    parser.add_argument("--json-output", default=DEFAULT_JSON_OUTPUT, help="拉取后保存的 JSON 路径")
    parser.add_argument("--output-dir", default=DEFAULT_OUTPUT_DIR, help="Markdown 输出目录")
    parser.add_argument("--max-per-file", type=int, default=DEFAULT_MAX_PER_FILE, help="单个文件最大 Issue 数")
    parser.add_argument("--page-size", type=int, default=DEFAULT_PAGE_SIZE, help="API 每页条数")
    parser.add_argument("--max-pages", type=int, default=None, help="最大拉取页数（默认全部）")

    args = parser.parse_args()

    try:
        import requests
    except ImportError:
        print("错误：需要安装 requests 库")
        print("  pip install requests")
        sys.exit(1)

    # ---------- 1. 获取数据 ----------
    solution_field_id = args.solution_field

    if args.json_file:
        print(f"从 JSON 文件读取: {args.json_file}")
        with open(args.json_file, "r", encoding="utf-8") as f:
            issues = json.load(f)
        if not isinstance(issues, list):
            print("错误：JSON 文件顶层不是数组")
            sys.exit(1)
        print(f"共加载 {len(issues)} 条 Issue")
        if solution_field_id:
            has_field = any(
                solution_field_id in i.get("fields", {})
                for i in issues[:5]
            )
            if has_field:
                print(f"解决方案字段: {solution_field_id} (JSON 中包含该字段)")
            else:
                print(f"提示：JSON 文件中不包含 {solution_field_id} 字段，建议从 API 重新拉取。")
        print()

    elif args.cookie:
        # 如果用户显式传了空字符串（--solution-field ""），则触发自动发现
        if not solution_field_id:
            solution_field_id, solution_field_name = discover_solution_field(
                requests, args.base_url, args.cookie
            )
            if solution_field_id:
                print("")
            else:
                print("  提示：将不包含解决方案内容。\n")
        else:
            print(f"解决方案字段: {solution_field_id}\n")

        issues = fetch_issues_from_jira(
            base_url=args.base_url,
            cookie=args.cookie,
            jql=args.jql,
            page_size=args.page_size,
            json_output=args.json_output,
            solution_field_id=solution_field_id,
            max_pages=args.max_pages,
        )
        if not issues:
            print("没有获取到数据，退出。")
            sys.exit(0)

    else:
        print("错误：请指定 --cookie 或 --json-file")
        print("示例：python jira_fetch_and_convert.py --cookie \"JSESSIONID=xxx; atlassian.xsrf.token=xxx\"")
        sys.exit(1)

    # ---------- 2. 按模块分组 ----------
    print("按模块分组中...")
    grouped = defaultdict(list)
    for issue in issues:
        category = get_category(issue)
        grouped[category].append(issue)

    print(f"共 {len(grouped)} 个模块分组\n")

    # ---------- 3. 生成 Markdown ----------
    print("生成 Markdown 文件...")
    stats = write_markdown_files(
        grouped, args.output_dir, args.max_per_file,
        solution_field_id=solution_field_id
    )

    print_statistics(
        grouped, stats, args.output_dir,
        solution_field_id=solution_field_id
    )


if __name__ == "__main__":
    main()