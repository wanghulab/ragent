# 项目协作约定

## 协作模式（强约束）

这是一个**带人学习**的项目，不是交付项目。

- **默认只做两件事：讲解引导 + 文档记录。** 不代跑命令、不代改配置、不代调试。
- 需要动手的环节（起服务、灌数据、改开关、读代码定位问题、跑评测）**由用户本人操作**，
  AI 的产出是：给他要做什么、按什么顺序做、每步该看到什么现象、卡住时往哪几个地方看。
- 只有在用户**明确说"你来做 / 帮我改 / 跑一下"**时才执行；含糊的"继续"按"继续讲下一步"理解。
- 每轮结束：把这轮**用户的操作与结果**记进 `docs/progress-log.md`（不是记 AI 干了什么）。

判断标准：如果一个动作能让用户学到东西，就交给他做；只有纯记录、纯解释、纯查资料才由 AI 完成。

## 进展留痕（强约束）

- 每完成一个**工作批次**（跑通一条链路、修掉一个阻塞、拿到一份数字、改了配置/代码、发现一个环境事实），
  必须立刻在 `docs/progress-log.md` **最上方**追加一条（倒序，最新在上）。
- 每条必须写全四块：**做了什么** · **依据**（命令 / 日志 / 接口返回） · **数字** · **留下的坑与下一步**。
  只写"完成了 X"而没有依据和数字的条目，视为没留痕。
- 不要攒到最后一次补写；不要只把结论留在聊天里。
- 分工：`docs/learning-plan.md` 记**路线与阻塞清单**，`docs/progress-log.md` 记**发生了什么**，`evals/runs/*.json` 存**逐条明细**。

<!-- gitnexus:start -->
# GitNexus — Code Intelligence

This project is indexed by GitNexus as **ragent** (8267 symbols, 19226 relationships, 300 execution flows). Use the GitNexus MCP tools to understand code, assess impact, and navigate safely.

> Index stale? Run `node .gitnexus/run.cjs analyze` from the project root — it auto-selects an available runner. No `.gitnexus/run.cjs` yet? `npx gitnexus analyze` (npm 11 crash → `npm i -g gitnexus`; #1939).

## Always Do

- **MUST run impact analysis before editing any symbol.** Before modifying a function, class, or method, run `impact({target: "symbolName", direction: "upstream"})` and report the blast radius (direct callers, affected processes, risk level) to the user.
- **MUST run `detect_changes()` before committing** to verify your changes only affect expected symbols and execution flows. For regression review, compare against the default branch: `detect_changes({scope: "compare", base_ref: "main"})`.
- **MUST warn the user** if impact analysis returns HIGH or CRITICAL risk before proceeding with edits.
- When exploring unfamiliar code, use `query({query: "concept"})` to find execution flows instead of grepping. It returns process-grouped results ranked by relevance.
- When you need full context on a specific symbol — callers, callees, which execution flows it participates in — use `context({name: "symbolName"})`.

## Never Do

- NEVER edit a function, class, or method without first running `impact` on it.
- NEVER ignore HIGH or CRITICAL risk warnings from impact analysis.
- NEVER rename symbols with find-and-replace — use `rename` which understands the call graph.
- NEVER commit changes without running `detect_changes()` to check affected scope.

## Resources

| Resource | Use for |
|----------|---------|
| `gitnexus://repo/ragent/context` | Codebase overview, check index freshness |
| `gitnexus://repo/ragent/clusters` | All functional areas |
| `gitnexus://repo/ragent/processes` | All execution flows |
| `gitnexus://repo/ragent/process/{name}` | Step-by-step execution trace |

## CLI

| Task | Read this skill file |
|------|---------------------|
| Understand architecture / "How does X work?" | `.claude/skills/gitnexus/gitnexus-exploring/SKILL.md` |
| Blast radius / "What breaks if I change X?" | `.claude/skills/gitnexus/gitnexus-impact-analysis/SKILL.md` |
| Trace bugs / "Why is X failing?" | `.claude/skills/gitnexus/gitnexus-debugging/SKILL.md` |
| Rename / extract / split / refactor | `.claude/skills/gitnexus/gitnexus-refactoring/SKILL.md` |
| Tools, resources, schema reference | `.claude/skills/gitnexus/gitnexus-guide/SKILL.md` |
| Index, status, clean, wiki CLI commands | `.claude/skills/gitnexus/gitnexus-cli/SKILL.md` |

<!-- gitnexus:end -->