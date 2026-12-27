# coding-questions

六十二道面试题（大多带 follow-up），Java 实现。每道题的每个 follow-up 都在上一个版本的基础上改，
新增 / 改动的代码用注释标出来：`// [FU2 NEW]`、`// [FU2 CHANGED]`。
对比相邻两个版本，就能看到这一步到底改了什么。

| 题目 | 代码 | 题面 + 思路 |
|---|---|---|
| Plant Disease Spread（植物病害扩散，base + FU1–FU4）<br>`OpenAI` `Anthropic` `Google` | `src/plantdisease/{base,fu1,fu2,fu3,fu4}/Solution.java` | [problems/plant-disease.md](problems/plant-disease.md) |
| GPU Credit System（GPU 额度系统，base + FU1）<br>`OpenAI` `Perplexity` | `src/gpucredit/{base,fu1}/CreditSystem.java` | [problems/gpu-credit.md](problems/gpu-credit.md) |
| Rectangle Board（矩形面板，base + FU1–FU3）<br>`OpenAI` | `src/rectangleboard/{base,fu1,fu2,fu3}/RectangleBoard.java` | [problems/rectangle-board.md](problems/rectangle-board.md) |
| Find Cluster Mode and Median（分布式众数 / 中位数，base + FU1）<br>`Anthropic` | `src/clustermode/{base,fu1}/Cluster.java` | [problems/cluster-mode-median.md](problems/cluster-mode-median.md) |
| Repair Bootloader Program（修复引导程序，base + FU1）<br>`Anthropic` | `src/bootloader/{base,fu1}/Solution.java` | [problems/bootloader.md](problems/bootloader.md) |
| Find Duplicate Files（找重复文件，base + FU1）<br>`Anthropic` `Harvey` `ElevenLabs` | `src/duplicatefiles/{base,fu1}/DuplicateFileFinder.java` | [problems/duplicate-files.md](problems/duplicate-files.md) |
| Design Banking System（银行系统，base + FU1–FU3）<br>`Anthropic` | `src/bankingsystem/{base,fu1,fu2,fu3}/BankingSystem.java` | [problems/banking-system.md](problems/banking-system.md) |
| Design In-memory Database with Backup（带 TTL 和备份的内存数据库，base + FU1–FU3）<br>`Anthropic` `xAI` | `src/inmemorydb/{base,fu1,fu2,fu3}/InMemoryDB.java` | [problems/in-memory-db.md](problems/in-memory-db.md) |
| Generate Function Profiling Events（采样 profiler 事件，base + FU1–FU2）<br>`Anthropic` | `src/profilerevents/{base,fu1,fu2}/Solution.java` | [problems/profiler-events.md](problems/profiler-events.md) |
| Design Durable Function Call Cache（可恢复的函数调用缓存，base + FU1）<br>`Anthropic` | `src/memocache/base/FunctionCallCache.java`、`src/memocache/fu1/DurableFunctionCallCache.java` | [problems/memo-cache.md](problems/memo-cache.md) |
| Design Recipe Management System（菜谱管理，base + FU1–FU3）<br>`Anthropic` | `src/recipemanager/{base,fu1,fu2,fu3}/RecipeManager.java` | [problems/recipe-manager.md](problems/recipe-manager.md) |
| Design Note-Taking System（笔记系统 SecondBrain，base + FU1–FU3） | `src/secondbrain/{base,fu1,fu2,fu3}/SecondBrainSystem.java` | [problems/second-brain.md](problems/second-brain.md) |
| Design a Task Assignment System（任务分配，base + FU1–FU3）<br>`Anthropic` | `src/taskmanager/{base,fu1,fu2,fu3}/TaskManager.java` | [problems/task-manager.md](problems/task-manager.md) |
| Design Worker Management System（员工考勤与薪资，base + FU1–FU3） | `src/workermanager/{base,fu1,fu2,fu3}/OfficeManager.java` | [problems/worker-manager.md](problems/worker-manager.md) |
| Fault-Tolerant Work Queue（带租约、重试和死信队列的任务队列，base + FU1）<br>`OpenAI` | `src/workqueue/{base,fu1}/WorkQueue.java` | [problems/work-queue.md](problems/work-queue.md) |
| Snapshot Social Graph（带快照的关注关系，base + FU1–FU2）<br>`OpenAI` | `src/socialgraph/{base,fu1,fu2}/SocialNetwork.java` | [problems/social-graph.md](problems/social-graph.md) |
| Chat Message Events Aggregation（滑动窗口事件统计，base + FU1–FU2）<br>`OpenAI` | `src/chatevents/{base,fu1,fu2}/ChatEventAggregator.java` | [problems/chat-events.md](problems/chat-events.md) |
| Guess Number with Delay（反馈延迟一次的猜数字，base + FU1）<br>`OpenAI` | `src/guessnumber/{base,fu1}/Solution.java` | [problems/guess-number.md](problems/guess-number.md) |
| Monster Team Battle（回合制怪兽对战，base + FU1–FU2）<br>`OpenAI` | `src/monsterbattle/{base,fu1,fu2}/BattleSimulator.java` | [problems/monster-battle.md](problems/monster-battle.md) |
| Design IP Range Iterator（IPv4 / CIDR / IPv6 迭代器，base + FU1–FU3）<br>`OpenAI` | `src/ipiterator/{base,fu1,fu2,fu3}/` | [problems/ip-iterator.md](problems/ip-iterator.md) |
| Data Labeling Task Scheduler（标注任务排班，base + FU1）<br>`OpenAI` | `src/labeling/{base,fu1}/Scheduler.java` | [problems/labeling.md](problems/labeling.md) |
| Design Persistent Key-Value Store（自定义二进制格式持久化，base + FU1）<br>`OpenAI` | `src/kvstore/{base,fu1}/` | [problems/kv-store.md](problems/kv-store.md) |
| Design Card Game III（两人三张牌比大小，base + FU1–FU2） | `src/cardgame3/{base,fu1,fu2}/CardGame.java` | [problems/card-game-3.md](problems/card-game-3.md) |
| Design Card Game II（四人发牌、出牌、计分，base + FU1–FU2）<br>`Scale AI` | `src/cardgame2/{base,fu1,fu2}/Game.java` | [problems/card-game-2.md](problems/card-game-2.md) |
| Maximum Grid Jumping Path（带跳跃次数限制的网格 DP，base + FU1–FU3） | `src/gridjump/{base,fu1,fu2,fu3}/Solution.java` | [problems/grid-jump.md](problems/grid-jump.md) |
| Dependency Version Check（找最早支持的版本，base + FU1）<br>`OpenAI` | `src/versioncheck/{base,fu1}/Solution.java` | [problems/version-check.md](problems/version-check.md) |
| ChatBot System（Away/Taco/Meet bot，FU1 多频道）<br>`OpenAI` | `src/chatbot/{base,fu1}/` | [problems/chatbot.md](problems/chatbot.md) |
| Toy Language Grammar（toString，FU1 类型推断）<br>`OpenAI` | `src/toylang/{base,fu1}/` | [problems/toy-language.md](problems/toy-language.md) |
| Rectangle Board 计数/撤销（5 个 part）<br>`OpenAI` | `src/rectcount/{base,fu1..fu4}/RectangleBoard.java` | [problems/rectangle-count.md](problems/rectangle-count.md) |
| Cloud Storage System（文件存储 + 用户容量 + 压缩，base + FU1–FU3）<br>`Anthropic` | `src/cloudstorage/{base,fu1,fu2,fu3}/CloudStorage.java` | [problems/cloud-storage.md](problems/cloud-storage.md) |
| Design Cluster Message Aggregation（树形集群上的计数与拓扑重建，base）<br>`OpenAI` | `src/clusteraggregation/base/Cluster.java` | [problems/cluster-message-aggregation.md](problems/cluster-message-aggregation.md) |
| Design In-Memory SQL（建表、插入时推断类型、多条件过滤 + 多列排序，base）<br>`OpenAI` | `src/inmemorysql/base/SQLManager.java` | [problems/in-memory-sql.md](problems/in-memory-sql.md) |
| Design a Spreadsheet with Formula Evaluation（电子表格公式求值，base + FU1 循环检测与缓存）<br>`OpenAI` `Harvey` `Ramp` `Google` | `src/spreadsheet/{base,fu1}/Spreadsheet.java` | [problems/spreadsheet.md](problems/spreadsheet.md) |
| Image Processing Pipeline（批量缩放旋转图片，并行、坏文件容错，base + FU1–FU3）<br>`Anthropic` | `src/imagepipeline/{base,fu1,fu2,fu3}/Pipeline.java` | [problems/image-pipeline.md](problems/image-pipeline.md) |
| Image Processor Job Service（单线程 FIFO 到线程池、取消、内存上限，base + FU1–FU2）<br>`Anthropic` | `src/imagejobservice/{base,fu1,fu2}/ImageJobService.java` | [problems/image-job-service.md](problems/image-job-service.md) |
| Agent Tool-Calling Loop（手写 LLM agent 循环、工具出错恢复、并行调用，base + FU1–FU2）<br>`Anthropic` | `src/agentloop/{base,fu1,fu2}/Agent.java` | [problems/agent-loop.md](problems/agent-loop.md) |
| Transactional KV Store（值计数、嵌套事务，base + FU1–FU2）<br>`Anthropic` | `src/txkv/{base,fu1,fu2}/KVStore.java` | [problems/transactional-kv.md](problems/transactional-kv.md) |
| Longest-Match Tokenizer（固定词表贪心最长匹配，base + FU1–FU2）<br>`Anthropic` | `src/tokenizer/{base,fu1,fu2}/Tokenizer.java` | [problems/tokenizer.md](problems/tokenizer.md) |
| Concurrent Web Crawler（单线程到多线程爬同域名网址，base + FU1–FU2）<br>`Anthropic` | `src/webcrawler/{base,fu1,fu2}/Crawler.java` | [problems/web-crawler.md](problems/web-crawler.md) |
| Memory Allocator（内存分配器，base + FU1–FU2）<br>`OpenAI` | `src/memoryallocator/{base,fu1,fu2}/MemoryAllocator.java` | [problems/memory-allocator.md](problems/memory-allocator.md) |
| Resumable Iterator（可保存、恢复的迭代器，嵌套列表，base + FU1–FU2）<br>`OpenAI` | `src/resumableiterator/{base,fu1,fu2}/ListIterator.java` | [problems/resumable-iterator.md](problems/resumable-iterator.md) |
| Modal Lock（读写模式锁、公平版本，base + FU1）<br>`OpenAI` | `src/modallock/{base,fu1}/ModalLock.java` | [problems/modal-lock.md](problems/modal-lock.md) |
| Notification Sender（每用户每天总上限和每个推广上限、并发，base + FU1–FU2）<br>`OpenAI` | `src/notificationsender/{base,fu1,fu2}/NotificationSender.java` | [problems/notification-sender.md](problems/notification-sender.md) |
| Graph Store（带类型和属性的边、自动反向边、入边索引，base + FU1–FU2）<br>`OpenAI` | `src/graphstore/{base,fu1,fu2}/GraphStore.java` | [problems/graph-store.md](problems/graph-store.md) |
| Merge Duplicate Transactions（60 秒内的重复交易合并：批量、流式、乱序容忍，base + FU1–FU2）<br>`Ramp` | `src/mergetransactions/base/TransactionMerger.java`、`fu1/StreamingMerger.java`、`fu2/LateTolerantMerger.java` | [problems/merge-transactions.md](problems/merge-transactions.md) |
| Card Range Obfuscation（BIN 卡号区间补洞：无重叠、可重叠后写覆盖、多 BIN 查询，base + FU1–FU2）<br>`Stripe` | `src/cardrange/{base,fu1,fu2}/CardRangeFiller.java`、`fu2/CardRangeIndex.java` | [problems/card-range.md](problems/card-range.md) |
| Split Tender Payment Processing（礼品卡优先的混合支付：单卡、多卡带过期、邮编附加费和退款，base + FU1–FU2）<br>`Stripe` | `src/splittender/{base,fu1,fu2}/SplitTender.java` | [problems/split-tender.md](problems/split-tender.md) |
| Deployment Window Scheduler（允许部署时段减冻结期：基础、时区和前 k 个、冻结期增删与查询，base + FU1–FU2）<br>`Stripe` | `src/deploywindow/{base,fu1}/DeploymentWindows.java`、`fu2/DeploymentScheduler.java` | [problems/deployment-window.md](problems/deployment-window.md) |
| Merchant Payout Reserve Calculator（商户放款预留金：费率加上限、按资金来源分别封顶、政策生效时间和总上限，base + FU1–FU2）<br>`Stripe` | `src/payoutreserve/{base,fu1,fu2}/PayoutReserve.java` | [problems/payout-reserve.md](problems/payout-reserve.md) |
| Payment Partner Routing（按国家币种轮询选合作银行：跳过不可用银行、平滑加权按百分比分流、被拒后重试和并发，base + FU1–FU2）<br>`Stripe` | `src/partnerrouting/{base,fu1,fu2}/PartnerRouter.java` | [problems/partner-routing.md](problems/partner-routing.md) |
| Delivery Cost System（司机按时薪计费：O(1) 总成本、按时间结算和待付金额、24 小时内同时在送的最多司机数，base + FU1–FU2）<br>`Rippling` | `src/deliverycost/{base,fu1,fu2}/DeliveryCost.java` | [problems/delivery-cost.md](problems/delivery-cost.md) |
| Function Retryer（函数重试器：固定间隔、指数退避加上限和抖动、只重试可恢复的错误、总时限、异步可取消、共享重试预算，base + FU1–FU2）<br>`Harvey` | `src/retryer/{base,fu1,fu2}/Retryer.java` | [problems/function-retryer.md](problems/function-retryer.md) |
| Source Tagging（按来源给段落打 XML 标签：重叠合并、多来源交叉切段、多阶段嵌套不冲突，base + FU1–FU2）<br>`Harvey` | `src/sourcetag/{base,fu1,fu2}/SourceTagger.java` | [problems/source-tagging.md](problems/source-tagging.md) |
| Linked Merchant Matching（关联商户：任一字段相同、按字段分数加权超过阈值、两跳和传递关联，base + FU1–FU2）<br>`Stripe` | `src/linkedmerchant/{base,fu1}/LinkedMerchants.java`、`fu2/MerchantLinks.java` | [problems/linked-merchant.md](problems/linked-merchant.md) |
| Monthly Calendar Without Date Libraries（不用日期库：1900-01-01 是星期一算星期几、闰年、打印周日开头的月历，标题按 Python center 居中，base + FU1–FU2）<br>`Stripe` | `src/monthcalendar/base/DateMath.java`、`fu1/MonthCalendar.java`、`fu2/CalendarPrinter.java` | [problems/month-calendar.md](problems/month-calendar.md) |
| KYC Business Verification（商户 KYC 校验：必填字段、描述符长度、通用描述符和违禁词整词匹配、公司名相似度，base + FU1–FU2）<br>`Stripe` | `src/kycverify/{base,fu1,fu2}/KycVerifier.java` | [problems/kyc-verify.md](problems/kyc-verify.md) |
| Strongest Five-Card Poker Hands（五张牌扑克找最强手牌：九种牌型和比大小、每手牌的名次、德州扑克 7 选 5，base + FU1–FU2）<br>`OpenAI` | `src/pokerhands/{base,fu1,fu2}/PokerHands.java` | [problems/poker-hands.md](problems/poker-hands.md) |
| Subscription and Usage-Based Billing Calculator（订阅和用量计费：月中换订阅按天折算、只在最后取整一次、用量按阶梯边际计价、纯新增订阅和同日换链校验，base + FU1–FU2）<br>`Stripe` | `src/subbilling/{base,fu1,fu2}/BillingCalculator.java` | [problems/subscription-billing.md](problems/subscription-billing.md) |
| Customer Revenue with Referrals（客户收入加推荐收入：直接推荐、多层嵌套推荐、按阈值找最低 k 个和按收入排前 k，操作列表加错误处理，base + FU1–FU2）<br>`Databricks` | `src/customerrevenue/{base,fu1,fu2}/RevenueTracker.java` | [problems/customer-revenue.md](problems/customer-revenue.md) |
| Task Manager with Child Tasks（任务管理：addTask 全面校验，printTasks 过滤排序，子任务递归打印，比父任务早到期的子任务整块排在父任务前面，标记完成和改负责人后缓存失效，base + FU1–FU2）<br>`Rippling` | `src/taskprint/{base,fu1,fu2}/TaskManager.java` | [problems/task-printer.md](problems/task-printer.md) |
| Connect Groups（均匀随机连通边集，Prüfer 序列） | `src/connectgroups/base/Solution.java` | [problems/connect-groups.md](problems/connect-groups.md) |
| Biased Coin Random Number Generator（偏置硬币生成公平随机位，FU1 均匀 0..n-1，拒绝时复用剩余随机性） | `src/biasedcoin/{base,fu1}/Solution.java` | [problems/biased-coin.md](problems/biased-coin.md) |

## Multithreading practice

Separate practice area for the P01–P09 multithreading exercises (extra work, not bank
questions): see [multithread/](multithread/). Each exercise has its own starter (only the
method signature — you write the implementation) and tests. Run them from inside
`multithread/` with `./run-tests.sh` (macOS / Linux) or `.\run-tests.ps1` (Windows).

## 目录结构

```
coding-questions/
├── src/                     # 解法，每个版本一个 package
│   ├── plantdisease/base … fu4/
│   ├── gpucredit/base, fu1/
│   ├── rectangleboard/base … fu3/
│   ├── clustermode/base, fu1/
│   ├── bootloader/base, fu1/
│   ├── duplicatefiles/base, fu1/   (+ FileSystem.java：模拟的文件系统)
│   ├── bankingsystem/base … fu3/
│   ├── inmemorydb/base … fu3/
│   ├── profilerevents/base … fu2/
│   ├── memocache/base, fu1/        (+ Json.java、InMemoryFileSystem.java、CachedFunction.java)
│   ├── recipemanager/base … fu3/
│   ├── secondbrain/base … fu3/
│   ├── taskmanager/base … fu3/
│   ├── workermanager/base … fu3/
│   ├── workqueue/base, fu1/
│   ├── socialgraph/base … fu2/
│   ├── chatevents/base … fu2/
│   ├── guessnumber/base, fu1/      (+ GuessServer.java、BatchGuessServer.java)
│   ├── monsterbattle/base … fu2/
│   ├── ipiterator/base … fu3/      (每个版本在前一版的文件旁边多一个类)
│   ├── labeling/base, fu1/
│   ├── kvstore/base, fu1/          (+ Medium.java)
│   ├── cardgame3/base … fu2/
│   ├── cardgame2/base … fu2/       (Game: nested Suit, Rank, Card, Deck, Player)
│   ├── gridjump/base … fu3/
│   ├── versioncheck/base, fu1/     (+ VersionChecker.java)
│   ├── chatbot/base, fu1/
│   ├── toylang/base, fu1/
│   ├── rectcount/base, fu1..fu4/
│   ├── cloudstorage/base … fu3/
│   ├── clusteraggregation/base/
│   ├── inmemorysql/base/
│   ├── imagepipeline/base … fu3/   (+ Image.java、ImageCodec.java、ImageStore.java)
│   ├── imagejobservice/base … fu2/
│   ├── agentloop/base … fu2/       (+ Messages.java)
│   ├── txkv/base … fu2/
│   ├── tokenizer/base … fu2/       (+ Trie.java)
│   ├── webcrawler/base … fu2/      (+ HtmlParser.java)
│   ├── memoryallocator/base … fu2/
│   ├── resumableiterator/base … fu2/ (+ ResumableIterator.java)
│   ├── modallock/base, fu1/
│   ├── notificationsender/base … fu2/
│   ├── graphstore/base … fu2/
│   ├── mergetransactions/base … fu2/
│   ├── cardrange/base … fu2/       (fu2 + CardRangeIndex.java)
│   ├── splittender/base … fu2/
│   ├── deploywindow/base … fu2/    (fu2 = DeploymentScheduler.java)
│   ├── payoutreserve/base … fu2/
│   ├── partnerrouting/base … fu2/
│   ├── deliverycost/base … fu2/
│   ├── retryer/base … fu2/
│   ├── sourcetag/base … fu2/
│   ├── linkedmerchant/base … fu2/  (fu2 = MerchantLinks.java)
│   ├── monthcalendar/base … fu2/   (DateMath.java → MonthCalendar.java → CalendarPrinter.java)
│   ├── kycverify/base … fu2/
│   ├── pokerhands/base … fu2/
│   ├── subbilling/base … fu2/
│   ├── customerrevenue/base … fu2/
│   ├── taskprint/base … fu2/
│   ├── connectgroups/base/
│   └── biasedcoin/base, fu1/
├── test/                    # 测试（只依赖 JDK，不需要 JUnit / Maven）
│   ├── AllTests.java        # 跑全部测试的入口
│   ├── plantdisease/PlantDiseaseTest.java
│   ├── gpucredit/CreditSystemTest.java
│   ├── rectangleboard/RectangleBoardTest.java
│   ├── clustermode/ClusterModeTest.java
│   ├── bootloader/BootloaderTest.java
│   ├── duplicatefiles/DuplicateFilesTest.java
│   ├── bankingsystem/BankingSystemTest.java
│   ├── inmemorydb/InMemoryDBTest.java
│   ├── profilerevents/ProfilerEventsTest.java
│   ├── memocache/MemoCacheTest.java
│   ├── recipemanager/RecipeManagerTest.java
│   ├── secondbrain/SecondBrainTest.java
│   ├── taskmanager/TaskManagerTest.java
│   ├── workermanager/OfficeManagerTest.java
│   ├── workqueue/WorkQueueTest.java
│   ├── socialgraph/SocialGraphTest.java
│   ├── chatevents/ChatEventsTest.java
│   ├── guessnumber/GuessNumberTest.java
│   ├── monsterbattle/MonsterBattleTest.java
│   ├── ipiterator/IpIteratorTest.java
│   ├── labeling/LabelingTest.java
│   ├── kvstore/KVStoreTest.java
│   ├── cardgame3/CardGame3Test.java
│   ├── cardgame2/CardGame2Test.java
│   ├── gridjump/GridJumpTest.java
│   ├── versioncheck/VersionCheckTest.java
│   ├── chatbot/ChatBotTest.java
│   ├── toylang/ToyLangTest.java
│   ├── rectcount/RectCountTest.java
│   ├── connectgroups/ConnectGroupsTest.java
│   ├── cloudstorage/CloudStorageTest.java
│   ├── clusteraggregation/ClusterAggregationTest.java
│   ├── inmemorysql/InMemorySQLTest.java
│   ├── imagepipeline/ImagePipelineTest.java
│   ├── imagejobservice/ImageJobServiceSuite.java  (+ base/、fu1/、fu2/ 各版本的测试)
│   ├── agentloop/AgentLoopTest.java
│   ├── txkv/TxKVTest.java
│   ├── tokenizer/TokenizerTest.java
│   ├── webcrawler/WebCrawlerTest.java
│   ├── memoryallocator/MemoryAllocatorTest.java
│   ├── resumableiterator/ResumableIteratorTest.java
│   ├── modallock/ModalLockTest.java
│   ├── notificationsender/NotificationSenderSuite.java  (+ base/、fu1/、fu2/)
│   ├── graphstore/GraphStoreSuite.java  (+ base/、fu1/、fu2/)
│   ├── mergetransactions/MergeTransactionsSuite.java  (+ base/、fu1/、fu2/)
│   ├── cardrange/CardRangeSuite.java  (+ Brute.java、base/、fu1/、fu2/)
│   ├── splittender/SplitTenderSuite.java  (+ Brute.java、base/、fu1/、fu2/)
│   ├── deploywindow/DeployWindowSuite.java  (+ Brute.java、base/、fu1/、fu2/)
│   ├── payoutreserve/PayoutReserveSuite.java  (+ base/、fu1/、fu2/)
│   ├── partnerrouting/PartnerRoutingSuite.java  (+ base/、fu1/、fu2/)
│   ├── deliverycost/DeliveryCostSuite.java  (+ base/、fu1/、fu2/)
│   ├── retryer/RetryerSuite.java  (+ base/、fu1/、fu2/)
│   ├── sourcetag/SourceTagSuite.java  (+ base/、fu1/、fu2/)
│   ├── linkedmerchant/LinkedMerchantSuite.java  (+ base/、fu1/、fu2/)
│   ├── monthcalendar/MonthCalendarSuite.java  (+ base/、fu1/、fu2/)
│   ├── kycverify/KycVerifySuite.java  (+ base/、fu1/、fu2/)
│   ├── pokerhands/PokerHandsTest.java
│   ├── subbilling/SubBillingSuite.java  (+ base/、fu1/、fu2/)
│   ├── customerrevenue/CustomerRevenueSuite.java  (+ base/、fu1/、fu2/)
│   ├── taskprint/TaskPrintSuite.java  (+ base/、fu1/、fu2/)
│   ├── biasedcoin/BiasedCoinTest.java
│   └── testutil/Check.java
├── problems/                # 题面、思路、题目里没说清楚的地方
├── run-tests.sh             # macOS / Linux
├── run-tests.ps1            # Windows PowerShell
├── multithread/             # multithreading practice (P01–P09), see multithread/README.md
└── .vscode/                 # VS Code 配置（源码路径 + 运行配置）
```

测试包括（每道题的每个版本至少 10 个手写 case）：
- 题目里的所有例子；
- 几个专门针对容易犯的 bug 的 case（比如 FU2 恢复后被重复感染、undo 用成了队列）；
- 随机对拍：植物病害每个版本都跟一个慢但显然正确的逐天暴力模拟比；
  矩形面板跟一个"每次修改前存一份完整快照"的参考实现比；
  分布式众数 / 中位数跟直接在整个数组上算的结果比；
  引导程序跟"把每一条 jump/next 都翻转试一遍"的暴力解比；
  重复文件跟"直接按内容字符串分组"比；
  银行系统跟一个"每步都存一份所有账户余额快照"的朴素实现比；
  内存数据库跟一个"所有字段放一个列表线性扫、备份整份拷贝"的朴素实现比；
  profiler 事件跟"每条路径用字符串当 key、用集合差算事件"的暴力解比。

## 在 VS Code 里运行

1. **装 Temurin JDK 25 LTS**（项目版本见 `.mise.toml`，可从 [Adoptium](https://adoptium.net/) 下载）。
   在终端里跑 `java -version` 和 `javac -version`，两个都要有输出。
2. **装 VS Code 插件** "Extension Pack for Java"（Microsoft 出的）。
3. **用 VS Code 打开 `coding-questions` 这个文件夹**：File → Open Folder，选 `coding-questions`，
   不要选整个 `Interview` 仓库，否则 `.vscode/settings.json` 里的源码路径不会生效。
   第一次打开等右下角 Java 插件加载完（状态栏显示 "Java: Ready"）。
4. **运行测试**，任选一种：
   - **Run and Debug 面板**（左侧栏 ▷ 图标，或 `Ctrl+Shift+D` / `Cmd+Shift+D`）：
     顶部下拉框选 "All tests"，按 F5。也可以只选某一道题的测试。
   - **直接点 Run**：打开 `test/AllTests.java`，点 `main` 方法上方的 "Run"。
   - **用终端**（`` Ctrl+` `` 打开）：
     ```bash
     ./run-tests.sh          # macOS / Linux
     ```
     ```powershell
     .\run-tests.ps1         # Windows PowerShell
     ```
     如果 PowerShell 提示不允许运行脚本，先执行一次
     `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`。

全部通过时最后一行是：

```
ALL PASSED (3368 checks)
```

有失败的话会打印 `FAIL <名字>: got ..., expected ...`，退出码为 1。

## 不用脚本，手动编译

```bash
javac -d out $(find src test -name '*.java')
java -cp out AllTests
```

## 想自己练

把某个版本的方法体删掉，自己重写，再跑测试；随机对拍能抓到例子覆盖不到的 bug。
