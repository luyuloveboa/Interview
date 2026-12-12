package imagejobservice;

import testutil.Check;

/** Runs the base and follow-up test classes of Image Processor Job Service. */
public class ImageJobServiceSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.timeoutMs = 30_000;                                  // the concurrency tests can take a few seconds
        imagejobservice.base.ImageJobServiceTest.run();
        imagejobservice.fu1.ImageJobServiceTest.run();
        imagejobservice.fu2.ImageJobServiceTest.run();
    }
}
