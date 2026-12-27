import java.io.*;
import java.util.*;
import testutil.Check;

/**
 * Runs every test suite, each in its own JVM, so a solution stuck in an infinite loop
 * (which Java cannot stop) only ends its own suite. Exit code 0 = all passed.
 *
 *   java -cp out AllTests                 all suites
 *   java -cp out AllTests "GPU credit"    one suite, in this JVM
 */
public class AllTests {
    static final Map<String, Runnable> SUITES = new LinkedHashMap<>();
    static {
        SUITES.put("Plant disease", plantdisease.PlantDiseaseTest::run);
        SUITES.put("GPU credit", gpucredit.CreditSystemTest::run);
        SUITES.put("Rectangle board", rectangleboard.RectangleBoardTest::run);
        SUITES.put("Cluster mode", clustermode.ClusterModeTest::run);
        SUITES.put("Bootloader", bootloader.BootloaderTest::run);
        SUITES.put("Duplicate files", duplicatefiles.DuplicateFilesTest::run);
        SUITES.put("Banking system", bankingsystem.BankingSystemTest::run);
        SUITES.put("In-memory DB", inmemorydb.InMemoryDBTest::run);
        SUITES.put("Profiler events", profilerevents.ProfilerEventsTest::run);
        SUITES.put("Memo cache", memocache.MemoCacheTest::run);
        SUITES.put("Recipe manager", recipemanager.RecipeManagerTest::run);
        SUITES.put("Second brain", secondbrain.SecondBrainTest::run);
        SUITES.put("Task manager", taskmanager.TaskManagerTest::run);
        SUITES.put("Worker manager", workermanager.OfficeManagerTest::run);
        SUITES.put("Work queue", workqueue.WorkQueueTest::run);
        SUITES.put("Social graph", socialgraph.SocialGraphTest::run);
        SUITES.put("Chat events", chatevents.ChatEventsTest::run);
        SUITES.put("Guess number", guessnumber.GuessNumberTest::run);
        SUITES.put("Monster battle", monsterbattle.MonsterBattleTest::run);
        SUITES.put("IP iterator", ipiterator.IpIteratorTest::run);
        SUITES.put("Data labeling", labeling.LabelingTest::run);
        SUITES.put("KV store", kvstore.KVStoreTest::run);
        SUITES.put("Card game III", cardgame3.CardGame3Test::run);
        SUITES.put("Card game II", cardgame2.CardGame2Test::run);
        SUITES.put("Grid jump", gridjump.GridJumpTest::run);
        SUITES.put("Version check", versioncheck.VersionCheckTest::run);
        SUITES.put("Chat bots", chatbot.ChatBotTest::run);
        SUITES.put("Toy language", toylang.ToyLangTest::run);
        SUITES.put("Rectangle count", rectcount.RectCountTest::run);
        SUITES.put("Connect groups", connectgroups.ConnectGroupsTest::run);
        SUITES.put("Cloud storage", cloudstorage.CloudStorageTest::run);
        SUITES.put("Cluster aggregation", clusteraggregation.ClusterAggregationTest::run);
        SUITES.put("In-memory SQL", inmemorysql.InMemorySQLTest::run);
        SUITES.put("Spreadsheet base", spreadsheet.SpreadsheetBaseTest::run);
        SUITES.put("Spreadsheet", spreadsheet.SpreadsheetTest::run);
        SUITES.put("Image pipeline", imagepipeline.ImagePipelineTest::run);
        SUITES.put("Image job service", imagejobservice.ImageJobServiceSuite::run);
        SUITES.put("Agent loop", agentloop.AgentLoopTest::run);
        SUITES.put("Transactional KV", txkv.TxKVTest::run);
        SUITES.put("Tokenizer", tokenizer.TokenizerTest::run);
        SUITES.put("Web crawler", webcrawler.WebCrawlerTest::run);
        SUITES.put("Memory allocator", memoryallocator.MemoryAllocatorTest::run);
        SUITES.put("Resumable iterator", resumableiterator.ResumableIteratorTest::run);
        SUITES.put("Modal lock", modallock.ModalLockTest::run);
        SUITES.put("Notification sender", notificationsender.NotificationSenderSuite::run);
        SUITES.put("Graph store", graphstore.GraphStoreSuite::run);
        SUITES.put("Merge transactions", mergetransactions.MergeTransactionsSuite::run);
        SUITES.put("Card range", cardrange.CardRangeSuite::run);
        SUITES.put("Split tender", splittender.SplitTenderSuite::run);
        SUITES.put("Deployment window", deploywindow.DeployWindowSuite::run);
        SUITES.put("Payout reserve", payoutreserve.PayoutReserveSuite::run);
        SUITES.put("Partner routing", partnerrouting.PartnerRoutingSuite::run);
        SUITES.put("Delivery cost", deliverycost.DeliveryCostSuite::run);
        SUITES.put("Function retryer", retryer.RetryerSuite::run);
        SUITES.put("Source tagging", sourcetag.SourceTagSuite::run);
        SUITES.put("Linked merchant", linkedmerchant.LinkedMerchantSuite::run);
        SUITES.put("Month calendar", monthcalendar.MonthCalendarSuite::run);
        SUITES.put("KYC verify", kycverify.KycVerifySuite::run);
        SUITES.put("Poker hands", pokerhands.PokerHandsTest::run);
        SUITES.put("Subscription billing", subbilling.SubBillingSuite::run);
        SUITES.put("Customer revenue", customerrevenue.CustomerRevenueSuite::run);
        SUITES.put("Task print", taskprint.TaskPrintSuite::run);
        SUITES.put("Biased coin", biasedcoin.BiasedCoinTest::run);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {                                    // child mode: run one suite, report counts
            Check.suite(args[0], SUITES.get(args[0]));
            System.out.println("##RESULT " + Check.passed + " " + Check.failed);
            for (String f : Check.failures()) System.out.println("##FAIL " + f);
            System.exit(Check.failed == 0 ? 0 : 1);
        }

        int passed = 0, failed = 0;
        List<String> failures = new ArrayList<>();
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        for (String name : SUITES.keySet()) {
            Process p = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "AllTests", name)
                    .redirectErrorStream(true).start();
            boolean reported = false;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                for (String line; (line = r.readLine()) != null; ) {
                    if (line.startsWith("##RESULT ")) {
                        String[] parts = line.split(" ");
                        passed += Integer.parseInt(parts[1]);
                        failed += Integer.parseInt(parts[2]);
                        reported = true;
                    } else if (line.startsWith("##FAIL ")) {
                        failures.add(line.substring(7));
                    } else {
                        System.out.println(line);
                    }
                }
            }
            int code = p.waitFor();
            if (!reported) {                                       // the child JVM itself died
                failed++;
                failures.add(name + " suite: JVM exited with code " + code + " before reporting");
            }
        }

        System.out.println();
        if (failed == 0) {
            System.out.println("ALL PASSED (" + passed + " checks)");
        } else {
            System.out.println(failed + " FAILED, " + passed + " passed. Failed checks:");
            for (String f : failures) System.out.println("  - " + f);
        }
        System.exit(failed == 0 ? 0 : 1);
    }
}
