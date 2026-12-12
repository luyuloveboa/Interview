package notificationsender;

import testutil.Check;

/** Runs the base and follow-up test classes of Notification Sender. */
public class NotificationSenderSuite {
    public static void main(String[] args) { run(); }

    public static void run() {
        Check.timeoutMs = 30_000;                                  // the concurrency tests can take a few seconds
        notificationsender.base.NotificationSenderTest.run();
        notificationsender.fu1.NotificationSenderTest.run();
        notificationsender.fu2.NotificationSenderTest.run();
    }
}
