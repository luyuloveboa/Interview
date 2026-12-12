# AI coding 轮例题（10 道，独立可运行）

题面根据面经重建，面试时先跟面试官确认细节。每道题的 md 最后一节讲在 AI 辅助轮里怎么拆解、怎么写 prompt、要验证什么。
通用做法见上一层的 [ai-coding-rules.md](../ai-coding-rules.md)。

只需要 JDK 17 或更新版本。在这个文件夹里运行 `bash run-tests.sh`（Windows 用 `.\run-tests.ps1`），全部通过时打印 `ALL PASSED (644 checks)`。只跑一道题：先跑一次脚本，然后 `java -cp out AllTests "Unix tail"`。

| 题目 | 公司 | 代码 | 测试 | 题解 |
|---|---|---|---|---|
| Support Workflow（客服请求工作流：规则分流、退款限额和幂等、状态机、支付重试、审计日志） | `DoorDash` | `src/supportflow/` | `test/supportflow/` | [problems/support-workflow.md](problems/support-workflow.md) |
| Expense Policy（公司卡报销策略引擎：单笔上限、屏蔽商户、最具体规则优先、日/月额度、配置解析） | `Rippling` | `src/expensepolicy/` | `test/expensepolicy/` | [problems/expense-policy.md](problems/expense-policy.md) |
| Runway Control（机场跑道调度：降落优先、最小间隔、多跑道、紧急抢占、线程安全、取消和延后） | `Canva` | `src/runwaycontrol/` | `test/runwaycontrol/` | [problems/runway-control.md](problems/runway-control.md) |
| Friend Recommendation（好友推荐：共同好友数排序、权重和排除、堆取 top-k、增量缓存、线程安全） | `Fireworks AI` | `src/friendrec/` | `test/friendrec/` | [problems/friend-recommendation.md](problems/friend-recommendation.md) |
| Log Attack Detection（日志攻击检测：滑动窗口暴力破解、路径扫描和突发、乱序流式输入） | `Fireworks AI` | `src/logattack/` | `test/logattack/` | [problems/log-attack-detection.md](problems/log-attack-detection.md) |
| LFU Ranking（O(1) LFU 缓存挡在慢排名 API 前，topN，并发未命中只调一次） | `LinkedIn` | `src/lfuranking/` | `test/lfuranking/` | [problems/lfu-ranking.md](problems/lfu-ranking.md) |
| JSON Entities（手写 JSON 解析、过滤、多字段排序、点号路径、游标分页、报错位置） | `LinkedIn` | `src/jsonentities/` | `test/jsonentities/` | [problems/json-entities.md](problems/json-entities.md) |
| Robot Grid（网格机器人指令、多机器人不相撞、最短指令串） | `Shopify` | `src/robotgrid/` | `test/robotgrid/` | [problems/robot-grid.md](problems/robot-grid.md) |
| Unix Tail（tail -n/-c 从末尾倒读、多文件、UTF-8 安全、跟踪追加和轮转） | `Shopify` | `src/unixtail/` | `test/unixtail/` | [problems/unix-tail.md](problems/unix-tail.md) |
| CSV LLM Classify（CSV 转 JSON、假 LLM 分批分类、重试退避、缓存、并发上限） | `Scale AI` | `src/csvclassify/` | `test/csvclassify/` | [problems/csv-llm-classify.md](problems/csv-llm-classify.md) |

每个 follow-up 是一个完整版本（`base`、`fu1`、`fu2`…），改动的地方标了 `[FUn NEW]` / `[FUn CHANGED]`。
